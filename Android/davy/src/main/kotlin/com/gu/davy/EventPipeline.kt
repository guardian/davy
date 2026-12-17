package com.gu.davy

import android.util.Log
import com.gu.davy.debug.DebugScreenData
import com.gu.davy.network.DeliveryOutcome
import com.gu.davy.network.EventTransport
import com.gu.davy.network.RequestBuilder
import com.gu.davy.network.RetryPolicy
import com.gu.davy.network.SendBackoff
import com.gu.davy.network.deliver
import com.gu.davy.payload.DavyJson
import com.gu.davy.payload.EventRecord
import com.gu.davy.payload.PendingEvent
import com.gu.davy.payload.Session
import com.gu.davy.platform.BackgroundSend
import com.gu.davy.platform.Diagnostics
import com.gu.davy.storage.FileEventStore
import com.gu.davy.storage.StoredEvent
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Saves logged events to disk, then sends them in batches.
 *
 * 1. [log] saves each event with [savePending].
 * 2. Sending starts when a batch is full, after the debounce interval, when the app moves to the
 *    background, or on [flush]: see [trySendPending].
 * 3. [sendNextDelivery] posts the oldest batch on the network thread, and [handleResponse] deals with
 *    the result, then sends the next batch.
 * 4. Sending stops ([stopSending]) once nothing is pending, a send fails, or the server asks for a
 *    pause. [SendBackoff] decides when it may resume.
 *
 * Every change to its state runs on one thread, the pipeline's, one at a time. Requests run on a
 * separate network thread, so new events keep being saved while a request is in flight.
 *
 * Rejected events are discarded so they don't block the queue. While events are pending after
 * backgrounding, a failure, or a pause, a [BackgroundSend] is scheduled for when sending could
 * resume, so they're sent even if the process stops first.
 */
internal class EventPipeline(
    private var session: Session,
    private val configuration: DavyConfiguration,
    private val storageDirectory: File,
    private val transport: EventTransport,
    retryPolicy: RetryPolicy,
    private val backgroundSend: BackgroundSend? = null,
) {
    /** Pending events to send in one request, all from the same session. */
    private class Delivery(val stored: List<StoredEvent>, val session: Session, val events: List<EventRecord>)

    /** A stored event, and the pending event decoded from it. */
    private class DecodedEvent(val stored: StoredEvent, val pending: PendingEvent)

    private val batchSize = configuration.batchSize.coerceAtLeast(1)
    private val requestBuilder = RequestBuilder(configuration)
    private val sendBackoff = SendBackoff(storageDirectory, requestBuilder.destination, retryPolicy)
    private val debugScreenData = DebugScreenData(
        historyLimit = configuration.debugHistoryLimit,
        readPendingEvents = { decodeDiscardingInvalid(store.oldest(store.count)).map { DavyDebugSnapshot.LoggedEvent(it.pending.event, it.pending.session) } },
        discardedCount = { store.discardedCount },
        runOnPipelineThread = ::runOnPipelineThread,
    )

    /** Runs every change to the state below, one at a time. */
    private val executor = ScheduledThreadPoolExecutor(1) {
        Thread(it, "Davy").apply { isDaemon = true }
    }.apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
        removeOnCancelPolicy = true
    }

    /** Sends one request at a time. */
    private val network: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "Davy network").apply { isDaemon = true }
    }

    private lateinit var store: FileEventStore
    private var debounce: ScheduledFuture<*>? = null

    /** Waits out a backoff or a server-requested pause, then sends again. */
    private var retry: ScheduledFuture<*>? = null

    /** When the current retry backoff ends, as a [System.currentTimeMillis] timestamp. */
    private var backoffUntil: Long? = null
    private var isDraining = false
    private var consecutiveFailures = 0

    /** When a server-requested pause ends, as a [System.currentTimeMillis] timestamp. */
    private var pausedUntil: Long? = null

    /** Whether a background send may be scheduled, including one left by an earlier launch. */
    private var mayHaveBackgroundSend = true

    /** Whether events are stored and sent. */
    private var mode = configuration.initialMode

    /** Sends pending events once the debounce interval passes without a new event. */
    private var debouncedSend: ScheduledFuture<*>? = null

    /** Waits out a backoff or a server-requested pause, then sends again. */
    private var scheduledRetry: ScheduledFuture<*>? = null

    /** Whether batches are being sent, one at a time, until nothing is pending, a send fails, or the server asks for a pause. */
    private var isSending = false

    /** The files of the events in the request in flight, which the maximum pending events don't count, since they're about to be removed. */
    private var inFlightFileNames = emptySet<String>()

    /** Called once the current sending attempt finishes, for [flush] callers waiting on it. */
    private val flushWaiters = mutableListOf<() -> Unit>()

    /** Whether discarding events over the maximum pending events has been logged, so it's logged once rather than for every event. */
    private var hasLoggedDiscardingOverMaxPendingEvents = false

    /**
     * Callbacks from [flush] and [sendInBackground] calls waiting for the current drain,
     * which sends the pending events on disk until none are left, or a request fails.
     * Several callers can wait on the same drain, since only one runs at a time.
     */
    private val flushCompletions = mutableListOf<() -> Unit>()

    /** Events the server responded to, oldest first, up to the debug history limit. */
    private val sentHistory = ArrayDeque<DavyDebugSnapshot.SentEvent>()

    /** Whether a background send may be scheduled, including one left by an earlier launch. */
    private var mayHaveBackgroundSend = true

    // Entry points, called by Davy from any thread

    /** Reads pending events from disk and starts sending any left over from a previous session. */
    fun start() {
        runOnPipelineThread {
            store = FileEventStore(File(storageDirectory, "events"))
            val leftoverCount = store.count
            discardExpired()
            discardOverMaxPending()
            sendBackoff.restore()
            if (sendBackoff.isPaused) schedulePauseEnd()
            debugScreenData.recordLeftovers(leftoverCount, store.loggedTimes)
            if (store.count > 0) trySendPending(ignoringBackoff = false) else cancelBackgroundSend()
        }
    }

    fun log(record: EventRecord) {
        runOnPipelineThread { savePending(record) }
    }

    fun addSessionInfo(info: Map<String, Any>, record: EventRecord) {
        runOnPipelineThread {
            session = session.addingInfo(info)
            savePending(record)
        }
    }

    /**
     * Sends all pending events, ignoring any retry backoff but not a server-requested pause, then
     * calls [onComplete] once the attempt finishes.
     */
    fun flush(onComplete: (() -> Unit)? = null) {
        val submitted = runOnPipelineThread {
            trySendPending(ignoringBackoff = true)
            if (onComplete != null) {
                if (isSending) flushWaiters += onComplete else onComplete()
            }
        }
        if (!submitted) onComplete?.invoke()
    }

    /**
     * Sends all pending events for a [BackgroundSend], then calls [onComplete] once the attempt
     * finishes. Unlike [flush], a retry backoff that hasn't ended is respected, since a newer
     * [BackgroundSend] was scheduled for its end. Once the backoff has ended, it sends even if the
     * retry timer hasn't fired yet, because the timer doesn't count time the device spends asleep.
     */
    fun sendInBackground(onComplete: () -> Unit) {
        val submitted = submit {
            requestSend(force = !isBackingOff())
            if (isDraining) flushCompletions += onComplete else onComplete()
        }
        if (!submitted) onComplete()
    }

    /**
     * Whether a retry backoff is in effect.
     * Unlike [retry], this counts time the device spends asleep.
     */
    private fun isBackingOff(): Boolean {
        val until = backoffUntil ?: return false
        return now() < until
    }

    /**
     * Sends pending events now, and schedules a [BackgroundSend] in case the process stops before
     * they're sent.
     */
    fun onAppBackgrounded() {
        runOnPipelineThread {
            trySendPending(ignoringBackoff = true)
            scheduleBackgroundSend(delayMillis = 0)
        }
    }

    /**
     * Changes whether events are stored and sent, first deleting every stored event and the debug
     * history if [deletingEvents] is set.
     */
    fun setMode(mode: DavyConfiguration.Mode, deletingEvents: Boolean) {
        runOnPipelineThread {
            if (deletingEvents) deleteEvents()
            if (mode == this.mode) return@runOnPipelineThread
            this.mode = mode
            when (mode) {
                DavyConfiguration.Mode.FULL -> {
                    Log.i(TAG, "Sending started")
                    if (store.count > 0) trySendPending(ignoringBackoff = false)
                }
                DavyConfiguration.Mode.LOCAL_ONLY -> {
                    Log.i(TAG, "Sending stopped; events will be stored but not sent")
                    debouncedSend?.cancel(false)
                    debouncedSend = null
                    cancelBackgroundSend()
                }
                DavyConfiguration.Mode.OFF -> {
                    Log.i(TAG, "Stopped; events will be neither stored nor sent")
                    debouncedSend?.cancel(false)
                    debouncedSend = null
                    cancelBackgroundSend()
                }
            }
        }
    }

    /** Stops sending. Pending events stay on disk for the next launch. */
    fun close() {
        submit {
            debounce?.cancel(false)
            retry?.cancel(false)
            notifySendFinished()
            debugListeners.clear()
        }
        executor.shutdown()
        network.shutdown()
    }

    /** Calls [onSnapshot] with the current [DavyDebugSnapshot], or an empty one if closed. */
    fun debugSnapshot(onSnapshot: (DavyDebugSnapshot) -> Unit) {
        if (!runOnPipelineThread { onSnapshot(debugScreenData.snapshot()) }) onSnapshot(DavyDebugSnapshot.EMPTY)
    }

    /** Calls [listener] with a snapshot now and after each change, until the returned [Closeable] is closed. */
    fun addDebugListener(listener: (DavyDebugSnapshot) -> Unit): Closeable {
        val token = Any()
        runOnPipelineThread { debugScreenData.addListener(token, listener) }
        return Closeable { runOnPipelineThread { debugScreenData.removeListener(token) } }
    }

    /** Forgets the events recorded as sent and the requests recorded as finished. */
    fun clearDebugHistory() {
        runOnPipelineThread { debugScreenData.clearHistory() }
    }

    // Saving events

    private fun savePending(record: EventRecord) {
        if (mode == DavyConfiguration.Mode.OFF) return
        val storedRecord = replaceIfTooLarge(record) ?: return
        try {
            store.append(
                DavyJson.pendingEvent(PendingEvent(session, storedRecord, requestBuilder.destination)
                    ).toByteArray(), storedRecord.timestampMillis
            )
        } catch (exception: IOException) {
            Log.e(TAG, "Failed to store event", exception)
            return
        }
        discardOverMaxPending()
        debugScreenData.recordLogged(session.id, storedRecord.timestampMillis)
        if (store.count >= batchSize) {
            trySendPending(ignoringBackoff = false)
        } else if (mode == DavyConfiguration.Mode.FULL) {
            scheduleDebouncedSend()
        }
    }

    /**
     * Returns [record] if it fits in the maximum event size, otherwise a `davy_event_too_large`
     * error in its place, or `null` if even that doesn't fit.
     */
    private fun replaceIfTooLarge(record: EventRecord): EventRecord? {
        val maxSize = configuration.maxEventSize
        val size = requestBuilder.size(record, session)
        if (size <= maxSize) return record

        val info = mutableMapOf<String, Any>(Event.REJECTED_NAME_INFO_KEY to record.name, Event.SIZE_INFO_KEY to size.toLong())
        // An error's diagnostics describe when it happened, so they're kept with the replacement.
        if (record.type == EventRecord.Type.ERROR) {
            record.info.orEmpty().filterKeys { it in Diagnostics.KEYS && it !in info }.forEach { (key, value) -> info[key] = value }
        }
        val replacement = EventRecord.from(Event.Error(Event.TOO_LARGE_ERROR_NAME, info), record.timestampMillis)
        if (requestBuilder.size(replacement, session) > maxSize) {
            Log.e(TAG, "Discarded event \"${record.name}\": $size bytes is over maxEventSize ($maxSize bytes)")
            return null
        }
        Log.e(TAG, "Replaced event \"${record.name}\" with \"${Event.TOO_LARGE_ERROR_NAME}\": $size bytes is over maxEventSize ($maxSize bytes)")
        return replacement
    }

    /** Discards events older than the maximum event age. */
    private fun discardExpired() {
        val count = store.count
        store.prune(now() - configuration.maxEventAge.inWholeMilliseconds)
        if (store.count != count) debugScreenData.changed()
    }

    /** Discards the oldest events over the maximum pending events, not counting any in a request in flight. */
    private fun discardOverMaxPending() {
        val limit = configuration.maxPendingEvents.coerceAtLeast(1)
        val discarded = store.discardOldest(limit, excluding = inFlightFileNames)
        if (discarded == 0) return
        if (!hasLoggedDiscardingOverMaxPending) {
            hasLoggedDiscardingOverMaxPending = true
            Log.e(TAG, "Discarding the oldest pending events: more than maxPendingEvents ($limit) are waiting to be sent")
        }
        debugScreenData.changed()
    }

    /**
     * Deletes every stored event, including any in a request in flight, so none can be retried, and
     * the debug history of sent events and requests, which include events' contents.
     */
    private fun deleteEvents() {
        val count = store.count
        store.discardAll()
        debugScreenData.clearHistory()
        Log.i(TAG, "Deleted $count stored event(s)")
    }

    // Sending

    private fun scheduleDebouncedSend() {
        debouncedSend?.cancel(false)
        debouncedSend = runOnPipelineThreadAfter(configuration.debounceInterval.inWholeMilliseconds) {
            debouncedSend = null
            trySendPending(ignoringBackoff = false)
        }
    }

    /**
     * Starts sending pending events, unless sending is stopped, already under way, or paused by the
     * server. [ignoringBackoff] sends now even if a retry after a failure is scheduled.
     */
    private fun trySendPending(ignoringBackoff: Boolean) {
        debouncedSend?.cancel(false)
        debouncedSend = null
        if (mode != DavyConfiguration.Mode.FULL) return
        // A server-requested pause is honored even when flushing; it ends by itself.
        if (sendBackoff.isPaused) return
        if (ignoringBackoff) {
            scheduledRetry?.cancel(false)
            scheduledRetry = null
            backoffUntil = null
        }
        if (scheduledRetry != null || isSending) return

        isSending = true
        discardExpired()
        sendNextDelivery()
    }

    /**
     * Sends the oldest pending batch on the network thread, or stops if none remain or sending was
     * stopped or paused. Checked before each request, so stopping takes effect after the one in flight.
     */
    private fun sendNextDelivery() {
        val delivery = if (mode == DavyConfiguration.Mode.FULL && !sendBackoff.isPaused) nextDelivery() else null
        if (delivery == null) {
            stopSending(afterFailure = false)
            return
        }
        try {
            inFlightFileNames = delivery.stored.mapTo(mutableSetOf()) { it.fileName }
            network.execute {
                val (outcome, request) = try {
                    postDelivery(delivery)
                } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
                    // Last-resort safety net: anything thrown here would crash the host app
                    Log.e(TAG, "Unexpected error sending events", exception)
                    DeliveryOutcome.Failed("Unexpected error: $exception") to null
                }
                runOnPipelineThread { handleResponse(delivery, outcome, request) }
            }
        } catch (_: RejectedExecutionException) {
            inFlightFileNames = emptySet()
            stopSending(afterFailure = false)
        }
    }

    /**
     * Runs on the network thread: builds and sends [delivery]'s request, returning what the response
     * means for its events and, if the debug screen keeps requests, a record of the request.
     */
    private fun postDelivery(delivery: Delivery): Pair<DeliveryOutcome, DavyDebugSnapshot.Request?> {
        val sentAt = now()
        val request = try {
            requestBuilder.request(delivery.session, delivery.events, sentAt)
        } catch (exception: IllegalArgumentException) {
            return DeliveryOutcome.Failed("Couldn't build request: ${exception.message}") to null
        }
        val start = System.nanoTime()
        val result = transport.deliver(request)
        val durationMillis = (System.nanoTime() - start) / 1_000_000
        if (configuration.debugHistoryLimit <= 0) return result.outcome to null
        return result.outcome to DebugScreenData.requestRecord(request, delivery.events, sentAt, durationMillis, result)
    }

    /** Deals with the server's response to [delivery], then sends the next delivery or stops. */
    private fun handleResponse(delivery: Delivery, outcome: DeliveryOutcome, request: DavyDebugSnapshot.Request?) {
        inFlightFileNames = emptySet()
        request?.let(debugScreenData::recordRequest)
        when (outcome) {
            DeliveryOutcome.Delivered -> {
                store.remove(delivery.stored)
                debugScreenData.recordSent(delivery.events, delivery.session, DavyDebugSnapshot.SentEvent.Outcome.Delivered)
                sendBackoff.recordSuccess()
                sendNextDelivery()
            }
            is DeliveryOutcome.Rejected -> {
                Log.e(TAG, "Discarding ${delivery.events.size} event(s) rejected with HTTP ${outcome.statusCode}")
                store.remove(delivery.stored)
                debugScreenData.recordSent(delivery.events, delivery.session, DavyDebugSnapshot.SentEvent.Outcome.Rejected(outcome.statusCode))
                sendNextDelivery()
            }
            is DeliveryOutcome.Throttled -> {
                Log.i(TAG, "Server asked to retry after ${outcome.retryAfterSeconds} seconds")
                sendBackoff.pause(outcome.retryAfterSeconds)
                debugScreenData.recordFailure("Server asked to retry after ${ceil(outcome.retryAfterSeconds).toLong()} seconds")
                stopSending(afterFailure = false)
            }
            is DeliveryOutcome.Failed -> {
                Log.e(TAG, "Failed to send ${delivery.events.size} event(s): ${outcome.reason}")
                debugScreenData.recordFailure(outcome.reason)
                stopSending(afterFailure = true)
            }
        }
    }

    /** Ends sending, then waits out a pause or a backoff before trying again, if there is one. */
    private fun stopSending(afterFailure: Boolean) {
        isSending = false
        // Events kept after a failure may push the count over the limit now that none are in flight.
        discardOverMaxPending()
        if (sendBackoff.isPaused) {
            schedulePauseEnd()
        } else if (afterFailure) {
            scheduleRetry()
        } else if (store.count == 0) {
            cancelBackgroundSend()
        }
        notifySendFinished()
    }

    /** Discards the oldest events over the maximum pending events, not counting any in a request in flight. */
    private fun discardEventsOverMaxPendingEvents() {
        val limit = configuration.maxPendingEvents.coerceAtLeast(1)
        val discarded = store.discardOldest(limit, excluding = sendingFileNames)
        if (discarded == 0) return
        if (!hasLoggedDiscardingOverMaxPendingEvents) {
            hasLoggedDiscardingOverMaxPendingEvents = true
            Log.e(TAG, "Discarding the oldest pending events: more than maxPendingEvents ($limit) are waiting to be sent")
        }
        debugStateDidChange()
    }

    private fun notifySendFinished() {
        val completions = flushCompletions.toList()
        flushCompletions.clear()
        completions.forEach { it() }
    }

    /**
     * The oldest pending events that can go in one request: up to `batchSize` events from the
     * same session.
     */
    private fun nextDelivery(): Delivery? {
        while (true) {
            val oldest = store.oldest(batchSize)
            if (oldest.isEmpty()) return null
            val decoded = decodeDiscardingInvalid(oldest)
            val session = decoded.firstOrNull()?.pending?.session ?: continue
            // Each request carries a single session, so take the leading run of events with the
            // same session; any later sessions (or later `session.info` values) go in the next
            // request.
            val run = decoded.takeWhile { it.pending.session == session }
            return Delivery(run.map { it.stored }, session, run.map { it.pending.event })
        }
    }

    /** Decodes [events], discarding invalid ones and ones not bound to the configured endpoint. */
    private fun decodeDiscardingInvalid(events: List<StoredEvent>): List<DecodedEvent> {
        val undecodable = mutableListOf<StoredEvent>()
        val otherDestination = mutableListOf<StoredEvent>()
        val decoded = events.mapNotNull { stored ->
            val pending = DavyJson.parsePendingEvent(stored.data.decodeToString())
            when {
                pending == null -> { undecodable += stored; null }
                pending.destination != requestBuilder.destination -> { otherDestination += stored; null }
                else -> DecodedEvent(stored, pending)
            }
        }
        if (undecodable.isNotEmpty()) {
            Log.e(TAG, "Discarding ${undecodable.size} undecodable event(s)")
            store.discard(undecodable)
        }
        if (otherDestination.isNotEmpty()) {
            Log.i(TAG, "Discarding ${otherDestination.size} event(s) without a matching destination")
            store.discard(otherDestination)
        }
        return decoded
    }

    // Waiting after failures and pauses

    private fun scheduleRetry() {
        setConsecutiveFailures(consecutiveFailures + 1)
        val backoffDuration = retryPolicy.backoffDuration(consecutiveFailures)
        retry?.cancel(false)
        backoffUntil = now() + backoffDuration.inWholeMilliseconds
        retry = schedule(backoffDuration.inWholeMilliseconds) {
            retry = null
            backoffUntil = null
            requestSend(force = false)
        }
        scheduleBackgroundSend(backoffDuration.inWholeMilliseconds)
    }

    /** Sends again once the server-requested pause ends. */
    private fun schedulePauseEnd() {
        if (!sendBackoff.isPaused) return
        scheduledRetry?.cancel(false)
        scheduledRetry = runOnPipelineThreadAfter(sendBackoff.pauseRemainingMillis()) {
            sendBackoff.endPause()
            scheduledRetry = null
            trySendPending(ignoringBackoff = false)
        }
        scheduleBackgroundSend(delayMillis = 0)
    }

    // Sending after the app closes

    /**
     * Schedules a [BackgroundSend] for after [delayMillis] and any server-requested pause, unless
     * nothing is pending or sending is stopped.
     */
    private fun scheduleBackgroundSend(delayMillis: Long) {
        val backgroundSend = backgroundSend ?: return
        if (mode != DavyConfiguration.Mode.FULL || store.count == 0) return
        backgroundSend.schedule(maxOf(delayMillis, sendBackoff.pauseRemainingMillis()))
        mayHaveBackgroundSend = true
    }

    private fun cancelBackgroundSend() {
        if (!mayHaveBackgroundSend) return
        backgroundSend?.cancel()
        mayHaveBackgroundSend = false
    }

    private fun pruneExpiredEvents() {
        val count = store.count
        store.prune(now() - configuration.maxEventAge.inWholeMilliseconds)
        if (store.count != count) debugStateDidChange()
    }

    private fun recordSent(delivery: Delivery, outcome: DavyDebugSnapshot.SentEvent.Outcome) {
        lastFailure = null
        val sentAt = now()
        sentCount += delivery.events.size
        recordActivity(sent = delivery.events.size, atMillis = sentAt)
        delivery.events.forEach { recordSessionEvent(delivery.session.id, it.timestampMillis) }
        val limit = configuration.debugHistoryLimit
        if (limit > 0) {
            delivery.events.takeLast(limit).forEach { record ->
                sentHistory.addLast(
                    DavyDebugSnapshot.SentEvent(
                        DavyDebugSnapshot.LoggedEvent(
                            record,
                            delivery.session
                        ), sentAt, outcome
                    )
                )
            }
            while (sentHistory.size > limit) sentHistory.removeFirst()
        }
        debugStateDidChange()
    }

    private fun recordFailure(reason: String) {
        lastFailure = DavyDebugSnapshot.Failure(reason, now())
        debugStateDidChange()
    }

    private fun recordRequest(request: DavyDebugSnapshot.Request) {
        requestHistory.addLast(request)
        while (requestHistory.size > configuration.debugHistoryLimit) requestHistory.removeFirst()
        debugStateDidChange()
    }

    /**
     * Counts events left over from earlier launches as logged when they were, so activity includes
     * every event this instance knows about. Called before any of this instance's events are
     * stored, so none are counted twice.
     */
    private fun recordLeftoverEventsAsLogged() {
        val start = DavyDebugSnapshot.activityStart(now())
        store.loggedTimes.filter { it >= start }.forEach { recordActivity(logged = 1, atMillis = it) }
    }

    /** Adds to the counts for the minute containing [atMillis], and forgets minutes that are now over an hour old. */
    private fun recordActivity(logged: Int = 0, sent: Int = 0, atMillis: Long) {
        val minute = DavyDebugSnapshot.Activity.minuteContaining(atMillis)
        val index = activity.indexOfFirst { it.minuteMillis == minute }
        if (index >= 0) {
            val current = activity[index]
            activity[index] = current.copy(logged = current.logged + logged, sent = current.sent + sent)
        } else {
            // Usually the newest minute, unless the clock moved backwards.
            val later = activity.indexOfFirst { it.minuteMillis > minute }
            activity.add(if (later >= 0) later else activity.size, DavyDebugSnapshot.Activity(minute, logged, sent))
        }
        val start = DavyDebugSnapshot.activityStart(now())
        activity.removeAll { it.minuteMillis < start }
    }

    /**
     * Moves the session's start earlier if this is the earliest of its events seen so far. Events
     * left over from earlier launches are seen as they're sent, or read back from disk for a
     * snapshot, so their sessions are known by the time a snapshot needs them.
     */
    private fun recordSessionEvent(sessionId: UUID, loggedAtMillis: Long) {
        val start = sessionStarts[sessionId]
        if (start == null || loggedAtMillis < start) sessionStarts[sessionId] = loggedAtMillis
    }

    /**
     * Every pending event read back from disk, discarding any that can't be decoded so the counts
     * add up, with the sent history, requests, last failure, counts, activity, and session starts.
     */
    private fun debugSnapshot(): DavyDebugSnapshot {
        val pending = decode(store.oldest(store.count)).map { DavyDebugSnapshot.LoggedEvent(it.event, it.session) }
        pending.forEach { recordSessionEvent(it.sessionId, it.timestampMillis) }
        val activityStart = DavyDebugSnapshot.activityStart(now())
        return DavyDebugSnapshot(
            pending = pending,
            sent = sentHistory.toList(),
            requests = requestHistory.toList(),
            loggedCount = loggedCount - store.discardedCount,
            sentCount = sentCount,
            lastFailure = lastFailure,
            activity = activity.filter { it.minuteMillis >= activityStart },
            sessionStarts = sessionStarts.filterValues { it >= activityStart }
                .map { (sessionId, date) -> DavyDebugSnapshot.SessionStart(sessionId, date) }
                .sortedBy { it.dateMillis },
        )
    }

    /**
     * Sends listeners a new snapshot once the current work is done, so a burst of changes, such as
     * many events logged at once, reads pending events from disk only once.
     */
    private fun debugStateDidChange() {
        if (debugListeners.isEmpty() || isDebugUpdateScheduled) return
        isDebugUpdateScheduled = true
        submit {
            isDebugUpdateScheduled = false
            if (debugListeners.isEmpty()) return@submit
            val snapshot = debugSnapshot()
            debugListeners.values.toList().forEach { it(snapshot) }
        }
    }

    private fun now() = System.currentTimeMillis()

    /** Runs [task] on the pipeline's thread, returning `false` if the pipeline is closed. */
    private fun runOnPipelineThread(task: () -> Unit): Boolean = try {
        executor.execute { runLogging(task) }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    /** Runs [task] on the pipeline's thread after [delayMillis], returning `null` if the pipeline is closed. */
    private fun runOnPipelineThreadAfter(delayMillis: Long, task: () -> Unit): ScheduledFuture<*>? = try {
        executor.schedule({ runLogging(task) }, delayMillis, TimeUnit.MILLISECONDS)
    } catch (_: RejectedExecutionException) {
        null
    }

    private fun runLogging(task: () -> Unit) {
        try {
            task()
        } catch (exception: Exception) {
            Log.e(TAG, "Unexpected error", exception)
        }
    }

    private companion object {
        const val TAG = "Davy"
    }
}
