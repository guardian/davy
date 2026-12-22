package com.gu.davy

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.gu.davy.network.EventTransport
import com.gu.davy.network.HttpResponse
import com.gu.davy.network.RetryPolicy
import com.gu.davy.payload.Session
import com.gu.davy.platform.WorkManagerBackgroundSend
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Checks that a real WorkManager runs Davy's worker, which retries failed sends with WorkManager's backoff. */
@RunWith(AndroidJUnit4::class)
class WorkManagerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "davy-work-manager-test")

    @Volatile
    private var response = HttpResponse(500, emptyMap())
    private val sentNames = CopyOnWriteArrayList<String>()
    private lateinit var telemetry: Davy

    @Before
    fun setUp() {
        directory.deleteRecursively()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setMinimumLoggingLevel(Log.DEBUG).build(),
        )
        val transport = EventTransport { request ->
            val response = response
            if (response.statusCode in 200..299) {
                val events = JSONObject(request.body.decodeToString()).getJSONArray("events")
                for (index in 0 until events.length()) sentNames += events.getJSONObject(index).getString("name")
            }
            response
        }
        telemetry = Davy(
            configuration = DavyConfiguration(endpoint = URI("https://example.com/events"), storageDirectory = directory),
            session = Session.start(context, "test"),
            storageDirectory = directory,
            transport = transport,
            retryPolicy = RetryPolicy(),
            captureDiagnostics = { emptyMap() },
            lifecycle = null,
            backgroundSend = WorkManagerBackgroundSend(context),
        )
    }

    @After
    fun tearDown() {
        telemetry.close()
        directory.deleteRecursively()
    }

    @Test
    fun aFailedSendIsRetriedByWorkManagerUntilItSucceeds() {
        telemetry.log(Event.Breadcrumb("checkout_started"))
        flushAndWait()

        val scheduled = uniqueWork()
        assertEquals(WorkInfo.State.ENQUEUED, scheduled.state)
        assertEquals(NetworkType.CONNECTED, scheduled.constraints.requiredNetworkType)

        // Still failing, so the worker asks WorkManager to retry.
        run(scheduled)
        val retrying = uniqueWork()
        assertEquals(WorkInfo.State.ENQUEUED, retrying.state)
        assertEquals(1, retrying.runAttemptCount)
        assertTrue(sentNames.isEmpty())

        response = HttpResponse(204, emptyMap())
        run(retrying)
        assertEquals(WorkInfo.State.SUCCEEDED, uniqueWork().state)
        assertEquals(listOf("checkout_started"), sentNames.toList())
    }

    @Test
    fun aServerRequestedPauseDelaysTheWork() {
        response = HttpResponse(503, mapOf("Retry-After" to "3600"))
        telemetry.log(Event.Breadcrumb("checkout_started"))
        flushAndWait()

        val scheduled = uniqueWork()
        assertEquals(WorkInfo.State.ENQUEUED, scheduled.state)
        // The hour the server asked for, lengthened by up to 10% at random.
        assertTrue("${scheduled.initialDelayMillis}", scheduled.initialDelayMillis in 3_590_000L..3_960_000L)
    }

    private fun flushAndWait() {
        val finished = CountDownLatch(1)
        telemetry.flush { finished.countDown() }
        assertTrue(finished.await(10, TimeUnit.SECONDS))
    }

    private fun uniqueWork(): WorkInfo =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkManagerBackgroundSend.WORK_NAME).get().single()

    /** Meets the work's network constraint and delay, then waits for the attempt the test WorkManager starts to finish. */
    private fun run(work: WorkInfo) {
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        driver.setAllConstraintsMet(work.id)
        driver.setInitialDelayMet(work.id)
        // The worker suspends while Davy sends, so the attempt finishes after the driver returns.
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val current = uniqueWork()
            if (current.state != WorkInfo.State.RUNNING && current.runAttemptCount > work.runAttemptCount) return
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for the work to run: $current" }
            Thread.sleep(10)
        }
    }
}
