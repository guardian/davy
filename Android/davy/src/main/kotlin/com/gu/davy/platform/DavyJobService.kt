package com.gu.davy.platform

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import com.gu.davy.Davy

/**
 * Sends pending events when Android runs a job scheduled by [JobSchedulerBackgroundSend].
 *
 * For this to work, the app must create [Davy] in `Application.onCreate`. Android often runs the
 * job after the app has closed, by starting its process in the background, which runs
 * `Application.onCreate` with no activities. If no instance exists then, the job does nothing and
 * the events are sent the next time the app creates one.
 */
internal class DavyJobService : JobService() {

    /** Starts sending pending events. Returns `true` so Android keeps the app running until [jobFinished] is called. */
    override fun onStartJob(params: JobParameters): Boolean {
        val davy = Davy.liveInstance()
        if (davy == null) {
            Log.e(TAG, "No Davy instance to send pending events; they'll be sent once one is created")
            return false
        }
        davy.sendInBackground { jobFinished(params, false) }
        return true
    }

    /** Called if Android interrupts the job. Returns `false`, since Davy schedules a new job itself if events are still pending. */
    override fun onStopJob(params: JobParameters): Boolean = false

    private companion object {
        const val TAG = "Davy"
    }
}
