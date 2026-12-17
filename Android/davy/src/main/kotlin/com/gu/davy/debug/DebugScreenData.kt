package com.gu.davy.debug

import com.gu.davy.DavyDebugSnapshot
import com.gu.davy.network.DeliveryOutcome
import com.gu.davy.network.DeliveryResult
import com.gu.davy.network.HttpRequest
import com.gu.davy.payload.EventRecord
import com.gu.davy.payload.Session
import java.util.UUID

/**
 * For debug purposes only: records what Davy sends, in memory, so the debug screen can show it.
 * Nothing here affects sending.
 *
 * Keeps recently sent events and requests, the last failure, counts, and activity per minute, up
 * to [com.gu.davy.DavyConfiguration.debugHistoryLimit]. Builds a [DavyDebugSnapshot] from them for
 * [com.gu.davy.DavyDebugActivity] and [com.gu.davy.Davy.debugSnapshot], and sends one to listeners
 * after each change.
 *
 * Not thread-safe: use it from the pipeline's thread.
 */
internal class DebugScreenData(
    /** How many sent events, and how many requests, to keep. */
    private val historyLimit: Int,
    /** Reads every pending event from disk, discarding any that can't be decoded. */
    private val readPendingEvents: () -> List<DavyDebugSnapshot.LoggedEvent>,
    /** How many events were discarded without being sent since the store was opened. */
    private val discardedCount: () -> Int,
    /** Queues a task on the pipeline's thread, to run after the tasks already queued. */
    private val runOnPipelineThread: (() -> Unit) -> Boolean,
) {
    /** Events the server responded to, oldest first, up to [historyLimit]. */
    private val sentHistory = ArrayDeque<DavyDebugSnapshot.SentEvent>()

    /** Requests in the order they finished, up to [historyLimit]. */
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

    private val listeners = linkedMapOf<Any, (DavyDebugSnapshot) -> Unit>()
    private var isUpdateScheduled = false

    /**
     * Counts the [count] events left over from earlier launches when the store was opened, and adds
     * those still pending, logged at [loggedTimes], to the activity. Called before any of this
     * instance's events are stored, so none are counted twice.
     */
    fun recordLeftovers(count: Int, loggedTimes: List<Long>) {
        loggedCount = count
        val start = DavyDebugSnapshot.activityStart(now())
        loggedTimes.filter { it >= start }.forEach { recordActivity(logged = 1, atMillis = it) }
    }

    /** Counts an event stored in the session [sessionId], logged at [loggedAtMillis]. */
    fun recordLogged(sessionId: UUID, loggedAtMillis: Long) {
        loggedCount += 1
        recordActivity(logged = 1, atMillis = loggedAtMillis)
        recordSessionEvent(sessionId, loggedAtMillis)
        changed()
    }

    /** Records [events], logged in [session], that the server responded to with [outcome]. */
    fun recordSent(events: List<EventRecord>, session: Session, outcome: DavyDebugSnapshot.SentEvent.Outcome) {
        lastFailure = null
        val sentAt = now()
        sentCount += events.size
        recordActivity(sent = events.size, atMillis = sentAt)
        events.forEach { recordSessionEvent(session.id, it.timestampMillis) }
        if (historyLimit > 0) {
            events.takeLast(historyLimit).forEach { record ->
                sentHistory.addLast(DavyDebugSnapshot.SentEvent(DavyDebugSnapshot.LoggedEvent(record, session), sentAt, outcome))
            }
            while (sentHistory.size > historyLimit) sentHistory.removeFirst()
        }
        changed()
    }

    fun recordFailure(reason: String) {
        lastFailure = DavyDebugSnapshot.Failure(reason, now())
        changed()
    }

    /** Records a finished request, built with [requestRecord]. */
    fun recordRequest(request: DavyDebugSnapshot.Request) {
        requestHistory.addLast(request)
        while (requestHistory.size > historyLimit) requestHistory.removeFirst()
        changed()
    }

    /** Forgets the events recorded as sent and the requests recorded as finished. */
    fun clearHistory() {
        sentHistory.clear()
        requestHistory.clear()
        changed()
    }

    /**
     * Every pending event read back from disk, discarding any that can't be decoded so the counts
     * add up, with the sent history, requests, last failure, counts, activity, and session starts.
     */
    fun snapshot(): DavyDebugSnapshot {
        val pending = readPendingEvents()
        pending.forEach { recordSessionEvent(it.sessionId, it.timestampMillis) }
        val activityStart = DavyDebugSnapshot.activityStart(now())
        return DavyDebugSnapshot(
            pending = pending,
            sent = sentHistory.toList(),
            requests = requestHistory.toList(),
            loggedCount = loggedCount - discardedCount(),
            sentCount = sentCount,
            lastFailure = lastFailure,
            activity = activity.filter { it.minuteMillis >= activityStart },
            sessionStarts = sessionStarts.filterValues { it >= activityStart }
                .map { (sessionId, date) -> DavyDebugSnapshot.SessionStart(sessionId, date) }
                .sortedBy { it.dateMillis },
        )
    }

    /** Calls [listener] with a snapshot now and after each change, until [removeListener] is called with [token]. */
    fun addListener(token: Any, listener: (DavyDebugSnapshot) -> Unit) {
        listeners[token] = listener
        listener(snapshot())
    }

    fun removeListener(token: Any) {
        listeners.remove(token)
    }

    fun removeAllListeners() {
        listeners.clear()
    }

    /**
     * Sends listeners a new snapshot once the current task is done, so a burst of changes, such as
     * many events logged at once, reads pending events from disk only once.
     */
    fun changed() {
        if (listeners.isEmpty() || isUpdateScheduled) return
        isUpdateScheduled = true
        runOnPipelineThread {
            isUpdateScheduled = false
            if (listeners.isNotEmpty()) {
                val snapshot = snapshot()
                listeners.values.toList().forEach { it(snapshot) }
            }
        }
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

    private fun now() = System.currentTimeMillis()

    companion object {
        /**
         * A record of [request], sending [events] at [sentAtMillis], for the debug screen. It only
         * reads its arguments, so unlike the rest of this class it's safe on the network thread.
         */
        fun requestRecord(
            request: HttpRequest,
            events: List<EventRecord>,
            sentAtMillis: Long,
            durationMillis: Long,
            result: DeliveryResult,
        ): DavyDebugSnapshot.Request = DavyDebugSnapshot.Request(
            id = UUID.randomUUID(),
            headers = request.headers.toMap(),
            body = request.body.decodeToString(),
            eventIds = events.map { it.id },
            sentAtMillis = sentAtMillis,
            durationMillis = durationMillis,
            statusCode = result.statusCode,
            outcome = when (val outcome = result.outcome) {
                is DeliveryOutcome.Delivered -> DavyDebugSnapshot.Request.Outcome.Delivered
                is DeliveryOutcome.Rejected -> DavyDebugSnapshot.Request.Outcome.Rejected
                is DeliveryOutcome.Throttled -> DavyDebugSnapshot.Request.Outcome.Throttled(outcome.retryAfterSeconds)
                is DeliveryOutcome.Failed -> DavyDebugSnapshot.Request.Outcome.Failed(outcome.reason)
            },
        )
    }
}
