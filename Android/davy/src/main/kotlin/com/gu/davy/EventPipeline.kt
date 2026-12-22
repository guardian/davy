package com.gu.davy

import android.util.Log
import com.gu.davy.network.DeliveryOutcome
import com.gu.davy.network.EventTransport
import com.gu.davy.network.RequestBuilder
import com.gu.davy.network.RetryPolicy
import com.gu.davy.network.deliver
import com.gu.davy.payload.DavyJson
import com.gu.davy.payload.EventRecord
import com.gu.davy.payload.Session
import com.gu.davy.platform.BackgroundSend
import com.gu.davy.platform.Diagnostics
import com.gu.davy.storage.FileEventStore
import com.gu.davy.storage.StoredEvent
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Processes logged events in order: persists them, then sends them.
 *
 * Every change to its state runs on a single thread, one at a time, like an actor. Requests run on
 * another thread, so new events keep being written to disk while a request is in flight, and their
 * outcomes are handled back on the state thread.
 *
 * Only one drain runs at a time; it sends pending events oldest first, one request at a time, until
 * the store is empty, a request fails, or the server asks for a pause.
 *
 * - A failure stops sending and schedules a retry with exponential backoff.
 * - A `Retry-After` pause stops all requests until it ends, even when flushing, and is persisted so
 *   a relaunch doesn't skip it.
 * - Rejected events are discarded so they don't block the queue.
 * - While events are pending after backgrounding, a failure, or a pause, a [BackgroundSend] is
 *   scheduled for when sending could resume, so they're sent even if the process stops first.
 */
internal class EventPipeline(
    private var session: Session,
    private val configuration: DavyConfiguration,
    private val storageDirectory: File,
    private val transport: EventTransport,
    private val retryPolicy: RetryPolicy,
    private val backgroundSend: BackgroundSend? = null,
) {
    /** Pending events to send in one request, all from the same session. */
    private class Delivery(val stored: List<StoredEvent>, val session: Session, val events: List<EventRecord>)

    private class Pending(val stored: StoredEvent, val session: Session, val event: EventRecord)

    private val batchSize = configuration.batchSize.coerceAtLeast(1)
    private val requestBuilder = RequestBuilder(configuration)
    private val pauseFile = File(storageDirectory, "paused-until-${requestBuilder.destination}")
    private val failuresFile = File(storageDirectory, "failures-${requestBuilder.destination}")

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

    /** The files of the events in the request in flight, which the maximum pending events don't count, since they're about to be removed. */
    private var sendingFileNames = emptySet<String>()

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

    /** Requests in the order they finished, up to the debug history limit. */
    private val requestHistory = ArrayDeque<DavyDebugSnapshot.Request>()

    /** The most recent failure to send, cleared once the server responds to a request. */
    private var lastFailure: DavyDebugSnapshot.Failure? = null

    /** Events logged and sent each minute, oldest first, back to an hour ago. */
    private val activity = mutableListOf<DavyDebugSnapshot.Activity>()

    /** Events left over from earlier launches when the store was opened, plus the events stored since, including any since discarded. */
    private var loggedCount = 0

    /** Events the server accepted or rejected since this instance was created. */
    private var sentCount = 0

    /** When the first event this instance knows about was logged, for each session. */
    private val sessionStarts = mutableMapOf<UUID, Long>()
    private val debugListeners = linkedMapOf<Any, (DavyDebugSnapshot) -> Unit>()
    private var isDebugUpdateScheduled = false

    /** Reads pending events from disk and starts sending any left over from a previous session. */
    fun start() {
        submit {
            store = FileEventStore(
                File(
                    storageDirectory,
                    "events"
                )
            )
            loggedCount = store.count
            pruneExpiredEvents()
            discardEventsOverMaxPendingEvents()
            restorePause()
            restoreConsecutiveFailures()
            recordLeftoverEventsAsLogged()
            if (store.count > 0) requestSend(force = false) else cancelBackgroundSend()
        }
    }

    fun log(record: EventRecord) {
        submit { persist(record) }
    }

    fun addSessionInfo(info: Map<String, Any>, record: EventRecord) {
        submit {
            session = session.addingInfo(info)
            persist(record)
        }
    }

    /**
     * Sends all pending events, ignoring any retry backoff but not a server-requested pause, then
     * calls [onComplete] once the attempt finishes.
     */
    fun flush(onComplete: (() -> Unit)? = null) {
        val submitted = submit {
            requestSend(force = true)
            if (onComplete != null) {
                if (isDraining) flushCompletions += onComplete else onComplete()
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
     * Schedules a [BackgroundSend] if events are pending, so they're sent even if the process stops
     * before the current attempt finishes. Called when the app moves to the background.
     */
    fun scheduleBackgroundSend() {
        submit { scheduleBackgroundSend(delayMillis = 0) }
    }

    /**
     * Changes whether events are stored and sent, first deleting every stored event and the debug
     * history if [deletingEvents] is set.
     */
    fun setMode(mode: DavyConfiguration.Mode, deletingEvents: Boolean) {
        submit {
            if (deletingEvents) deleteEvents()
            if (mode == this.mode) return@submit
            this.mode = mode
            when (mode) {
                DavyConfiguration.Mode.FULL -> {
                    Log.i(TAG, "Sending started")
                    if (store.count > 0) requestSend(force = false)
                }
                DavyConfiguration.Mode.LOCAL_ONLY -> {
                    Log.i(TAG, "Sending stopped; events will be stored but not sent")
                    debounce?.cancel(false)
                    debounce = null
                    cancelBackgroundSend()
                }
                DavyConfiguration.Mode.OFF -> {
                    Log.i(TAG, "Stopped; events will be neither stored nor sent")
                    debounce?.cancel(false)
                    debounce = null
                    cancelBackgroundSend()
                }
            }
        }
    }

    /**
     * Deletes every stored event, including any in a request in flight, so none can be retried, and
     * the debug history of sent events and requests, which include events' contents.
     */
    private fun deleteEvents() {
        val count = store.count
        store.discardAll()
        sentHistory.clear()
        requestHistory.clear()
        Log.i(TAG, "Deleted $count stored event(s)")
        debugStateDidChange()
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
        if (!submit { onSnapshot(debugSnapshot()) }) onSnapshot(DavyDebugSnapshot.EMPTY)
    }

    /** Calls [listener] with a snapshot now and after each change, until the returned [Closeable] is closed. */
    fun addDebugListener(listener: (DavyDebugSnapshot) -> Unit): Closeable {
        val token = Any()
        submit {
            debugListeners[token] = listener
            listener(debugSnapshot())
        }
        return Closeable { submit { debugListeners.remove(token) } }
    }

    /** Forgets the events recorded as sent and the requests recorded as finished. */
    fun clearDebugHistory() {
        submit {
            sentHistory.clear()
            requestHistory.clear()
            debugStateDidChange()
        }
    }

    private fun persist(record: EventRecord) {
        if (mode == DavyConfiguration.Mode.OFF) return
        val storedRecord = recordWithinMaxEventSize(record) ?: return
        try {
            store.append(
                DavyJson.pendingEvent(session, storedRecord, requestBuilder.destination)
                    .toByteArray(), storedRecord.timestampMillis
            )
        } catch (exception: IOException) {
            Log.e(TAG, "Failed to store event", exception)
            return
        }
        loggedCount += 1
        discardEventsOverMaxPendingEvents()
        recordActivity(logged = 1, atMillis = storedRecord.timestampMillis)
        recordSessionEvent(session.id, storedRecord.timestampMillis)
        debugStateDidChange()
        if (store.count >= batchSize) {
            requestSend(force = false)
        } else if (mode == DavyConfiguration.Mode.FULL) {
            scheduleDebouncedSend()
        }
    }

    /**
     * Returns [record] if it fits in the maximum event size, otherwise a `davy_event_too_large`
     * error in its place, or `null` if even that doesn't fit.
     */
    private fun recordWithinMaxEventSize(record: EventRecord): EventRecord? {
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

    private fun scheduleDebouncedSend() {
        debounce?.cancel(false)
        debounce = schedule(configuration.debounceInterval.inWholeMilliseconds) {
            debounce = null
            requestSend(force = false)
        }
    }

    /**
     * Starts draining pending events unless sending is stopped, a drain is already running, or the
     * server asked for a pause. [force] skips any retry backoff currently in effect.
     */
    private fun requestSend(force: Boolean) {
        debounce?.cancel(false)
        debounce = null
        if (mode != DavyConfiguration.Mode.FULL) return
        // A server-requested pause is honored even when flushing; it ends by itself.
        if (pausedUntil != null) return
        if (force) {
            retry?.cancel(false)
            retry = null
            backoffUntil = null
        }
        if (retry != null || isDraining) return

        isDraining = true
        pruneExpiredEvents()
        sendNext()
    }

    /**
     * Sends the next pending delivery, or finishes the drain if none remain, or sending is stopped
     * or paused. Checked before each request, so stopping takes effect after the one in flight.
     */
    private fun sendNext() {
        val delivery = if (mode == DavyConfiguration.Mode.FULL && pausedUntil == null) nextDelivery() else null
        if (delivery == null) {
            finishDrain(failed = false)
            return
        }
        try {
            sendingFileNames = delivery.stored.mapTo(mutableSetOf()) { it.fileName }
            network.execute {
                val (outcome, request) = try {
                    send(delivery)
                } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
                    // Last-resort safety net: anything thrown here would crash the host app
                    Log.e(TAG, "Unexpected error sending events", exception)
                    DeliveryOutcome.Failed("Unexpected error: $exception") to null
                }
                submit { finish(delivery, outcome, request) }
            }
        } catch (_: RejectedExecutionException) {
            // Closed, so nothing more is sent.
            sendingFileNames = emptySet()
            finishDrain(failed = false)
        }
    }

    /**
     * Builds and sends [delivery]'s request, returning what the result means for its events and, if
     * the request was sent and the debug history keeps requests, a record of it.
     */
    private fun send(delivery: Delivery): Pair<DeliveryOutcome, DavyDebugSnapshot.Request?> {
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

        val record = DavyDebugSnapshot.Request(
            id = UUID.randomUUID(),
            headers = request.headers.toMap(),
            body = request.body.decodeToString(),
            eventIds = delivery.events.map { it.id },
            sentAtMillis = sentAt,
            durationMillis = durationMillis,
            statusCode = result.statusCode,
            outcome = when (val outcome = result.outcome) {
                DeliveryOutcome.Delivered -> DavyDebugSnapshot.Request.Outcome.Delivered
                is DeliveryOutcome.Rejected -> DavyDebugSnapshot.Request.Outcome.Rejected
                is DeliveryOutcome.Throttled -> DavyDebugSnapshot.Request.Outcome.Throttled(outcome.retryAfterSeconds)
                is DeliveryOutcome.Failed -> DavyDebugSnapshot.Request.Outcome.Failed(outcome.reason)
            },
        )
        return result.outcome to record
    }

    private fun finish(delivery: Delivery, outcome: DeliveryOutcome, request: DavyDebugSnapshot.Request?) {
        sendingFileNames = emptySet()
        request?.let(::recordRequest)
        when (outcome) {
            DeliveryOutcome.Delivered -> {
                store.remove(delivery.stored)
                recordSent(delivery, DavyDebugSnapshot.SentEvent.Outcome.Delivered)
                setConsecutiveFailures(0)
                sendNext()
            }
            is DeliveryOutcome.Rejected -> {
                Log.e(TAG, "Discarding ${delivery.events.size} event(s) rejected with HTTP ${outcome.statusCode}")
                store.remove(delivery.stored)
                recordSent(delivery, DavyDebugSnapshot.SentEvent.Outcome.Rejected(outcome.statusCode))
                sendNext()
            }
            is DeliveryOutcome.Throttled -> {
                Log.i(TAG, "Server asked to retry after ${outcome.retryAfterSeconds} seconds")
                pause(outcome.retryAfterSeconds)
                recordFailure("Server asked to retry after ${ceil(outcome.retryAfterSeconds).toLong()} seconds")
                finishDrain(failed = false)
            }
            is DeliveryOutcome.Failed -> {
                Log.e(TAG, "Failed to send ${delivery.events.size} event(s): ${outcome.reason}")
                recordFailure(outcome.reason)
                finishDrain(failed = true)
            }
        }
    }

    private fun finishDrain(failed: Boolean) {
        isDraining = false
        // Events kept after a failure may push the count over the limit now that none are in flight.
        discardEventsOverMaxPendingEvents()
        if (pausedUntil != null) {
            schedulePauseEnd()
        } else if (failed) {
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
            val batch = store.oldest(batchSize)
            if (batch.isEmpty()) return null
            val decoded = decode(batch)
            val session = decoded.firstOrNull()?.session ?: continue
            // Each request carries a single session, so take the leading run of events with the
            // same session; any later sessions (or later `session.info` values) go in the next
            // request.
            val run = decoded.takeWhile { it.session == session }
            return Delivery(run.map { it.stored }, session, run.map { it.event })
        }
    }

    /** Discards invalid records and records not bound to the configured endpoint. */
    private fun decode(batch: List<StoredEvent>): List<Pending> {
        val undecodable = mutableListOf<StoredEvent>()
        val otherDestination = mutableListOf<StoredEvent>()
        val decoded = batch.mapNotNull { stored ->
            val pending = DavyJson.parsePendingEvent(stored.data.decodeToString())
            when {
                pending == null -> { undecodable += stored; null }
                pending.third != requestBuilder.destination -> { otherDestination += stored; null }
                else -> Pending(stored, pending.first, pending.second)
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

    /**
     * Updates the number of failures in a row, which sets the backoff, and stores it so a relaunch,
     * such as one started by a [BackgroundSend], continues the backoff rather than restarting it.
     */
    private fun setConsecutiveFailures(count: Int) {
        // Already saved usually due to successful send, so skip the disk
        if (count == consecutiveFailures) return
        consecutiveFailures = count

        try {
            if (count == 0) {
                failuresFile.delete()
            } else {
                val temporary = File(storageDirectory, "${failuresFile.name}.tmp")
                temporary.writeText(count.toString())
                if (!temporary.renameTo(failuresFile)) throw IOException("Failed to move $temporary into place")
            }
        } catch (exception: IOException) {
            Log.e(TAG, "Failed to store the failure count", exception)
        }
    }

    /** Continues the backoff from a previous launch. */
    private fun restoreConsecutiveFailures() {
        val stored = try {
            failuresFile.readText().trim().toIntOrNull()
        } catch (_: IOException) {
            null
        }
        consecutiveFailures = stored?.coerceAtLeast(0) ?: 0
    }

    /** Pauses sending for a server's `Retry-After` value, unless a longer pause is already set. */
    private fun pause(retryAfterSeconds: Double) {
        val until = now() + retryPolicy.pause(retryAfterSeconds).inWholeMilliseconds
        val current = pausedUntil
        if (current != null && current >= until) return
        pausedUntil = until
        try {
            val temporary = File(storageDirectory, "${pauseFile.name}.tmp")
            temporary.writeText(until.toString())
            if (!temporary.renameTo(pauseFile)) throw IOException("Failed to move $temporary into place")
        } catch (exception: IOException) {
            Log.e(TAG, "Failed to store pause", exception)
        }
    }

    /** Resumes a pause stored by a previous launch, if it hasn't ended yet. */
    private fun restorePause() {
        val stored = try {
            pauseFile.readText().trim().toLongOrNull()
        } catch (_: IOException) {
            null
        }
        val now = now()
        if (stored == null || stored <= now) {
            pauseFile.delete()
            return
        }
        // Capped in case the device clock moved backwards since the pause was stored.
        pausedUntil = minOf(stored, now + retryPolicy.maxRetryAfter.inWholeMilliseconds)
        schedulePauseEnd()
    }

    private fun schedulePauseEnd() {
        val until = pausedUntil ?: return
        retry?.cancel(false)
        retry = schedule((until - now()).coerceAtLeast(0)) {
            pausedUntil = null
            retry = null
            pauseFile.delete()
            requestSend(force = false)
        }
        scheduleBackgroundSend(delayMillis = 0)
    }

    /**
     * Schedules a [BackgroundSend] for after [delayMillis] and any server-requested pause, unless
     * nothing is pending or sending is stopped.
     */
    private fun scheduleBackgroundSend(delayMillis: Long) {
        val backgroundSend = backgroundSend ?: return
        if (mode != DavyConfiguration.Mode.FULL || store.count == 0) return
        val pause = pausedUntil?.let { it - now() } ?: 0
        backgroundSend.schedule(maxOf(delayMillis, pause))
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
    private fun submit(task: () -> Unit): Boolean = try {
        executor.execute { runLogging(task) }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun schedule(delayMillis: Long, task: () -> Unit): ScheduledFuture<*>? = try {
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
