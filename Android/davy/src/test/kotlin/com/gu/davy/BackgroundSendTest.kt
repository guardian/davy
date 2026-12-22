package com.gu.davy

import com.gu.davy.network.RetryPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Android only: sending pending events with a JobScheduler job, even after the app has closed. */
class BackgroundSendTest {
    private val directories = mutableListOf<File>()
    private val instances = mutableListOf<Davy>()

    private fun directory(): File = temporaryDirectory().also { directories += it }

    private fun Davy.tracked(): Davy = also { instances += it }

    /** No jitter, so delays are exact: 1, 2, 4, then 8 seconds for failures in a row. */
    private val exactRetryPolicy = RetryPolicy(initialDelay = 1.seconds, maxDelay = 1.hours, jitter = 0.0)

    @After
    fun tearDown() {
        instances.forEach(Davy::close)
        directories.forEach { it.deleteRecursively() }
    }

    @Test
    fun backgroundingWithPendingEventsSchedulesABackgroundSendUntilTheyAreSent() {
        val transport = MockTransport().apply { setFailing(true) }
        val backgroundSend = FakeBackgroundSend()
        val lifecycle = FakeLifecycle()
        val telemetry = makeDavy(directory(), transport, lifecycle = lifecycle, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        lifecycle.moveToForeground()
        lifecycle.moveToBackground()
        assertTrue(waitUntil { backgroundSend.isScheduled })
        assertTrue("${backgroundSend.scheduledDelays}", 0L in backgroundSend.scheduledDelays)
        // The failed send has finished once it schedules its retry, so the flush below starts a new one.
        assertTrue(waitUntil { backgroundSend.scheduledDelays.any { it > 0 } })

        transport.setFailing(false)
        telemetry.flushAndWaitBlocking()
        assertEquals(listOf("checkout_started"), transport.sentNames)
        assertFalse(backgroundSend.isScheduled)
    }

    @Test
    fun failuresScheduleABackgroundSendAfterTheRetryDelay() {
        val transport = MockTransport().apply { setFailing(true) }
        val backgroundSend = FakeBackgroundSend()
        val telemetry = makeDavy(directory(), transport, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()

        // The tests' retry policy waits 60 seconds, shortened by up to half at random.
        assertTrue(backgroundSend.isScheduled)
        val delay = backgroundSend.scheduledDelays.single()
        assertTrue("$delay", delay in 30_000L..60_000L)
    }

    @Test
    fun serverRequestedPausesDelayTheBackgroundSend() {
        val transport = MockTransport().apply { respond(503, mapOf("Retry-After" to "3600")) }
        val backgroundSend = FakeBackgroundSend()
        val telemetry = makeDavy(directory(), transport, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()

        // The hour the server asked for, lengthened by up to 10% at random.
        assertTrue(backgroundSend.isScheduled)
        val delay = backgroundSend.scheduledDelays.last()
        assertTrue("$delay", delay in 3_590_000L..3_960_000L)
    }

    @Test
    fun stoppingCancelsTheBackgroundSend() {
        val transport = MockTransport().apply { setFailing(true) }
        val backgroundSend = FakeBackgroundSend()
        val telemetry = makeDavy(directory(), transport, backgroundSend = backgroundSend).tracked()
        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()
        assertTrue(backgroundSend.isScheduled)

        telemetry.stop()
        // Processed after stopping, so stopping has taken effect once it returns.
        telemetry.flushAndWaitBlocking()

        assertFalse(backgroundSend.isScheduled)
    }

    @Test
    fun nothingIsScheduledWithoutPendingEventsOrWhileStopped() {
        val transport = MockTransport().apply { setFailing(true) }
        val backgroundSend = FakeBackgroundSend()
        val lifecycle = FakeLifecycle()
        val telemetry = makeDavy(
            directory(),
            transport,
            initialMode = DavyConfiguration.Mode.LOCAL_ONLY,
            lifecycle = lifecycle,
            backgroundSend = backgroundSend,
        ).tracked()

        // Nothing pending.
        lifecycle.moveToForeground()
        lifecycle.moveToBackground()
        // Pending, but sending is stopped.
        telemetry.log(Event.Breadcrumb("checkout_started"))
        lifecycle.moveToForeground()
        lifecycle.moveToBackground()
        telemetry.flushAndWaitBlocking()

        assertTrue("${backgroundSend.scheduledDelays}", backgroundSend.scheduledDelays.isEmpty())
    }

    @Test
    fun retryBackoffSurvivesRelaunch() {
        val directory = directory()
        val transport = MockTransport().apply { setFailing(true) }
        val first = makeDavy(directory, transport, retryPolicy = exactRetryPolicy)
        first.log(Event.Breadcrumb("checkout_started"))
        repeat(3) { first.flushAndWaitBlocking() }
        first.close()

        val backgroundSend = FakeBackgroundSend()
        makeDavy(directory, transport, retryPolicy = exactRetryPolicy, backgroundSend = backgroundSend).tracked()

        // The fourth failure in a row, rather than the first.
        assertTrue(waitUntil { backgroundSend.scheduledDelays.isNotEmpty() })
        assertEquals(8_000L, backgroundSend.scheduledDelays.first())
    }

    @Test
    fun aSuccessfulSendResetsTheStoredBackoff() {
        val directory = directory()
        val transport = MockTransport().apply { setFailing(true) }
        val first = makeDavy(directory, transport, retryPolicy = exactRetryPolicy)
        first.log(Event.Breadcrumb("checkout_started"))
        repeat(3) { first.flushAndWaitBlocking() }
        transport.setFailing(false)
        first.flushAndWaitBlocking()
        first.close()

        transport.setFailing(true)
        val backgroundSend = FakeBackgroundSend()
        val relaunched = makeDavy(directory, transport, retryPolicy = exactRetryPolicy, backgroundSend = backgroundSend).tracked()
        relaunched.log(Event.Breadcrumb("checkout_finished"))
        relaunched.flushAndWaitBlocking()

        assertEquals(1_000L, backgroundSend.scheduledDelays.first())
    }

    @Test
    fun theBackgroundSendRespectsARetryBackoffThatHasNotEnded() {
        val transport = MockTransport().apply { setFailing(true) }
        val telemetry = makeDavy(directory(), transport, backgroundSend = FakeBackgroundSend()).tracked()
        telemetry.log(Event.Breadcrumb("checkout_started"))
        // Fails, starting the tests' backoff of at least 30 seconds.
        telemetry.flushAndWaitBlocking()
        val attempts = transport.attempts

        val finished = CountDownLatch(1)
        telemetry.sendInBackground { finished.countDown() }

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(attempts, transport.attempts)
    }

    @Test
    fun theJobFindsTheOpenInstance() {
        val telemetry = makeDavy(directory(), MockTransport())
        assertSame(telemetry, Davy.liveInstance())

        telemetry.close()

        assertNull(Davy.liveInstance())
    }
}
