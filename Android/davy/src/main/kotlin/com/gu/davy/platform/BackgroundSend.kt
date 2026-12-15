package com.gu.davy.platform

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import java.io.File

/** Asks Android to send pending events later, even if the app's process has stopped by then. */
internal interface BackgroundSend {
    /** Sends pending events once the device is online and [delayMillis] have passed, replacing any earlier request. */
    fun schedule(delayMillis: Long)

    /** Withdraws the request, for example once nothing is pending. */
    fun cancel()
}

/**
 * Schedules a [DavyJobService] job for the instance using [storageDirectory]. Android runs it once
 * the device is online, starting the app's process if needed, and drops it if the device restarts.
 */
internal class JobSchedulerBackgroundSend(context: Context, storageDirectory: File) : BackgroundSend {
    private val context = context.applicationContext
    private val storagePath = storageDirectory.absolutePath

    // One job per storage directory. On Android 14 and later, Davy's jobs have their own namespace,
    // so they can't replace the app's jobs with the same ID.
    private val jobId = "davy:$storagePath".hashCode()

    private val scheduler: JobScheduler? by lazy {
        val scheduler = this.context.getSystemService(JobScheduler::class.java)
        if (scheduler != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            scheduler.forNamespace(NAMESPACE)
        } else {
            scheduler
        }
    }

    override fun schedule(delayMillis: Long) {
        val job = JobInfo.Builder(jobId, ComponentName(context, DavyJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(delayMillis.coerceAtLeast(0))
            .setExtras(PersistableBundle().apply { putString(DavyJobService.EXTRA_STORAGE_DIRECTORY, storagePath) })
            .build()
        try {
            scheduler?.schedule(job)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Failed to schedule sending pending events in the background", exception)
        }
    }

    override fun cancel() {
        try {
            scheduler?.cancel(jobId)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Failed to cancel sending pending events in the background", exception)
        }
    }

    companion object {
        private const val TAG = "Davy"

        /** Davy's own job namespace on Android 14 and later. */
        const val NAMESPACE = "com.gu.davy"
    }
}
