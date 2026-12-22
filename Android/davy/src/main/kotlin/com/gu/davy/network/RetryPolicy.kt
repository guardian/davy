package com.gu.davy.network

import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

// Backoff after failures (initialDelay, maxDelay, jitter, backoffDuration) is removed: WorkManager does it.
// Retry-After stays custom, as the server sets how long to wait, which WorkManager's backoff can't do.
/** How long to wait before sending again after a server-requested pause. Retries after failures are WorkManager's. */
internal data class RetryPolicy(
    /**
     * The longest `Retry-After` delay honored. Longer values are capped, so a misconfigured server
     * can't stop delivery indefinitely.
     */
    val maxRetryAfter: Duration = 24.hours,
    /**
     * The most a `Retry-After` delay is randomly lengthened by, as a fraction of the delay. Retries
     * are never earlier than the server asked.
     */
    val retryAfterJitter: Double = 0.1,
) {
    /**
     * The pause for a server's `Retry-After` value in seconds: at least 1 second, at most
     * [maxRetryAfter], then lengthened by a random amount of up to [retryAfterJitter].
     */
    fun pause(retryAfterSeconds: Double): Duration {
        val pause = retryAfterSeconds.coerceIn(1.0, maxRetryAfter.inWholeMilliseconds / 1000.0)
        return (pause * (1 + retryAfterJitter * Random.nextDouble())).seconds
    }
}
