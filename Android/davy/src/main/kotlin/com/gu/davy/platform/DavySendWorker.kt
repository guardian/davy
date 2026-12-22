package com.gu.davy.platform

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.gu.davy.Davy
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Sends pending events when WorkManager runs the work scheduled by [WorkManagerBackgroundSend].
 * Returns [Result.retry] if sending fails, so WorkManager tries again with its exponential backoff.
 *
 * WorkManager often runs it after the app has closed, by starting its process in the background,
 * which runs `Application.onCreate` with no activities, so the app must create [Davy] there. If no
 * instance exists, the events are sent the next time the app creates one.
 */
internal class DavySendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val davy = Davy.liveInstance()
        if (davy == null) {
            Log.e(TAG, "No Davy instance to send pending events; they'll be sent once one is created")
            return Result.success()
        }
        // Replaces DavyJobService. JobService ran on the main thread, so it had to return straight
        // away and call jobFinished later. CoroutineWorker instead waits here for the send to finish,
        // without holding a thread, and returns the result. If WorkManager stops the work, the send
        // carries on in Davy, and the next run waits for that same send instead of starting another.
        val failed = suspendCancellableCoroutine { continuation ->
            davy.sendFromWorker { sendFailed -> continuation.resume(sendFailed) }
        }
        // retry() hands the timing to WorkManager's backoff, which replaces Davy's own retry timer.
        return if (failed) Result.retry() else Result.success()
    }

    private companion object {
        const val TAG = "Davy"
    }
}
