package com.gu.davy.platform

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

/**
 * Asks WorkManager to send pending events once the device is online, even if the app's process has
 * stopped by then. WorkManager owns the timing: retries after failures use its exponential backoff.
 */
internal interface BackgroundSend {
    /** Sends once online. Keeps a send already scheduled, such as one waiting out a backoff or pause. */
    fun schedule()

    /** Like [schedule], after a failed send, so it waits before trying again. */
    fun scheduleAfterFailure()

    /** Replaces any scheduled send with one after a server-requested pause of [delayMillis]. */
    fun scheduleAfterPause(delayMillis: Long)

    fun cancel()
}

/** Schedules [DavySendWorker] as unique work, so there's at most one send scheduled at a time. */
internal class WorkManagerBackgroundSend(context: Context) : BackgroundSend {
    private val workManager: WorkManager? by lazy {
        try {
            WorkManager.getInstance(context)
        } catch (exception: IllegalStateException) {
            Log.e(TAG, "WorkManager isn't initialized, so pending events are only sent while the app is running", exception)
            null
        }
    }

    // KEEP: a send already scheduled, such as a retry waiting out WorkManager's backoff, keeps its
    // timing rather than being reset by backgrounding or another failure.
    override fun schedule() = enqueue(delayMillis = 0, ExistingWorkPolicy.KEEP)

    override fun scheduleAfterFailure() = enqueue(WorkRequest.MIN_BACKOFF_MILLIS, ExistingWorkPolicy.KEEP)

    // REPLACE: a server's Retry-After pause wins over any backoff WorkManager had scheduled.
    override fun scheduleAfterPause(delayMillis: Long) = enqueue(delayMillis, ExistingWorkPolicy.REPLACE)

    override fun cancel() {
        workManager?.cancelUniqueWork(WORK_NAME)
    }

    private fun enqueue(delayMillis: Long, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequest.Builder(DavySendWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
            // Replaces Davy's own backoff: 10s, doubling each retry, capped by WorkManager at 5 hours.
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()
        workManager?.enqueueUniqueWork(WORK_NAME, policy, request)
    }

    companion object {
        private const val TAG = "Davy"
        const val WORK_NAME = "com.gu.davy.send"
    }
}
