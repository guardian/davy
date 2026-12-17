package com.gu.davy.network

import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.time.Duration

/**
 * Decides when sending telemetry events may resume after failure. Applies an exponential backoff
 * after failed sends, and any pause the server asks for with `Retry-After`. Both are saved to disk,
 * so a relaunch, such as one started by the background job, keeps waiting rather than sending
 * straight away.
 *
 * Not thread-safe: use it from the pipeline's thread.
 */
internal class SendBackoff(
    private val storageDirectory: File,
    /** Identifies the endpoint, so switching endpoints doesn't carry over the old one's backoff. */
    destination: String,
    private val retryPolicy: RetryPolicy,
) {
    private val failuresFile = File(storageDirectory, "failures-$destination")
    private val pauseFile = File(storageDirectory, "paused-until-$destination")

    /** Failed sends in a row, which set the backoff. */
    private var consecutiveFailures = 0

    /** When a server-requested pause ends, in milliseconds since 1970, or `null` if there's none. */
    private var pausedUntil: Long? = null

    /** Whether the server asked for a pause that hasn't ended yet. Nothing is sent until it ends. */
    val isPaused: Boolean get() = pausedUntil != null

    /** Continues the backoff and any pause saved by a previous launch. Called once, at startup. */
    fun restore() {
        consecutiveFailures = read(failuresFile)?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        val storedPause = read(pauseFile)?.toLongOrNull()
        val now = now()
        if (storedPause == null || storedPause <= now) {
            pauseFile.delete()
            return
        }
        // The pause is saved as a time, so if the device's clock has since been set back, it would
        // look longer than the server asked for. Cap it at the longest pause the server can ask for.
        pausedUntil = minOf(storedPause, now + retryPolicy.maxRetryAfter.inWholeMilliseconds)
    }

    /** Counts a failed send, and returns how long to wait before sending again. */
    fun recordFailure(): Duration {
        setConsecutiveFailures(consecutiveFailures + 1)
        return retryPolicy.backoffDuration(consecutiveFailures)
    }

    /** Resets the backoff after a successful send. */
    fun recordSuccess() {
        setConsecutiveFailures(0)
    }

    /** Pauses sending for a server's `Retry-After` value, unless a longer pause is already set. */
    fun pause(retryAfterSeconds: Double) {
        val until = now() + retryPolicy.pause(retryAfterSeconds).inWholeMilliseconds
        val current = pausedUntil
        if (current != null && current >= until) return
        pausedUntil = until
        save(pauseFile, until.toString(), "pause")
    }

    /** Ends the pause, once its time has passed. */
    fun endPause() {
        pausedUntil = null
        pauseFile.delete()
    }

    /** How long until the pause ends, in milliseconds, or `0` if there's no pause. */
    fun pauseRemainingMillis(): Long = pausedUntil?.let { (it - now()).coerceAtLeast(0) } ?: 0

    private fun setConsecutiveFailures(count: Int) {
        // Already saved usually due to successful send, so skip the disk
        if (count == consecutiveFailures) return
        consecutiveFailures = count
        if (count == 0) {
            failuresFile.delete()
        } else {
            save(failuresFile, count.toString(), "the failure count")
        }
    }

    private fun read(file: File): String? = try {
        file.readText().trim()
    } catch (_: IOException) {
        null
    }

    /** Writes [value] to [file] through a temporary file, so a crash never leaves part of it. */
    private fun save(file: File, value: String, description: String) {
        try {
            val temporary = File(storageDirectory, "${file.name}.tmp")
            temporary.writeText(value)
            if (!temporary.renameTo(file)) throw IOException("Failed to move $temporary into place")
        } catch (exception: IOException) {
            Log.e(TAG, "Failed to store $description", exception)
        }
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val TAG = "Davy"
    }
}
