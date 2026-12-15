package com.gu.davy.platform

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import com.gu.davy.Davy

/**
 * Sends pending events when Android runs a job scheduled by [JobSchedulerBackgroundSend].
 *
 * Android may start the app's process to run it, which runs `Application.onCreate` but no
 * activities, so it uses the instance the app creates there. Without one, the events wait until an
 * instance is created, usually on the next launch.
 */
internal class DavyJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val davy = Davy.liveInstance()
        if (davy == null) {
            Log.e(TAG, "No Davy instance to send pending events; they'll be sent once one is created")
            return false
        }
        davy.flush { jobFinished(params, false) }
        return true
    }

    // Davy schedules a new job itself if events are still pending
    override fun onStopJob(params: JobParameters): Boolean = false

    private companion object {
        const val TAG = "Davy"
    }
}
