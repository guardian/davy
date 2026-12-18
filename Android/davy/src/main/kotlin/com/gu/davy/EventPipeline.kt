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
    private val executor = ScheduledThreadPoolExecutor(1) { Thread(it, "Davy").apply { isDaemon = true } }.apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
        removeOnCancelPolicy = true
    }

    /** Sends one request at a time. */
    private val network: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "Davy network").apply { isDaemon = true }
    }

    private lateinit var store: FileEventStore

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
    private var hasLoggedDiscardingOverMaxPending = false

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
        runOnPipelineThread {
            debouncedSend?.cancel(false)
            scheduledRetry?.cancel(false)
            notifyFlushWaiters()
            debugScreenData.removeAllListeners()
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
            store.append(DavyJson.pendingEvent(PendingEvent(session, storedRecord, requestBuilder.destination)).toByteArray(), storedRecord.timestampMillis)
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
        notifyFlushWaiters()
    }

    /** Tells [flush] callers that the current sending attempt has finished. */
    private fun notifyFlushWaiters() {
        val waiters = flushWaiters.toList()
        flushWaiters.clear()
        waiters.forEach { it() }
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
        val backoffDuration = sendBackoff.recordFailure()
        scheduledRetry?.cancel(false)
        scheduledRetry = runOnPipelineThreadAfter(backoffDuration.inWholeMilliseconds) {
            scheduledRetry = null
            trySendPending(ignoringBackoff = false)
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
