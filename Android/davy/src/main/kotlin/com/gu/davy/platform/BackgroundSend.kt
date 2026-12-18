package com.gu.davy.platform

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log

/** Asks Android to send pending events later, even if the app's process has stopped by then. */
internal interface BackgroundSend {
    /** Sends pending events once the device is online and [delayMillis] have passed, replacing any earlier request. */
    fun schedule(delayMillis: Long)

    /** Withdraws the request, for example once nothing is pending. */
    fun cancel()
}

/**
 * Schedules a [DavyJobService] job. Android runs it once the device is online, starting the app's
 * process if needed, and drops it if the device restarts.
 */
internal class JobSchedulerBackgroundSend(context: Context) : BackgroundSend {

    private val context = context.applicationContext

    private val scheduler: JobScheduler? by lazy {
        val scheduler = this.context.getSystemService(JobScheduler::class.java)
        if (scheduler != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            scheduler.forNamespace(NAMESPACE)
        } else {
            scheduler
        }
    }

    override fun schedule(delayMillis: Long) {
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, DavyJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(delayMillis.coerceAtLeast(0))
            .build()
        try {
            scheduler?.schedule(job)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Failed to schedule sending pending events in the background", exception)
        }
    }

    override fun cancel() {
        try {
            scheduler?.cancel(JOB_ID)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Failed to cancel sending pending events in the background", exception)
        }
    }

    companion object {
        private const val TAG = "Davy"
        const val NAMESPACE = "com.gu.davy"
        val JOB_ID = NAMESPACE.hashCode()
    }
}
