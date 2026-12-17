package com.gu.davy.payload

/**
 * An event as stored on disk, together with the session it was logged in, so events left over
 * from a previous launch are still sent with their original session.
 */
internal data class PendingEvent(
    val session: Session,
    val event: EventRecord,
    /** Identifies the endpoint the event is for. `null` in events stored by older versions, which can't be sent. */
    val destination: String? = null,
)
