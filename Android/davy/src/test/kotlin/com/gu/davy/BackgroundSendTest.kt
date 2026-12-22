package com.gu.davy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Android only: handing sending off to WorkManager, which retries and sends after the app has closed. */
class BackgroundSendTest {
    private val directories = mutableListOf<File>()
    private val instances = mutableListOf<Davy>()

    private fun directory(): File = temporaryDirectory().also { directories += it }

    private fun Davy.tracked(): Davy = also { instances += it }

    @After
    fun tearDown() {
        instances.forEach(Davy::close)
        directories.forEach { it.deleteRecursively() }
    }

    @Test
    fun backgroundingWithPendingEventsSchedulesASendUntilTheyAreSent() {
        val transport = MockTransport()
        val backgroundSend = FakeBackgroundSend()
        val lifecycle = FakeLifecycle()
        val telemetry = makeDavy(directory(), transport, lifecycle = lifecycle, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        lifecycle.moveToForeground()
        lifecycle.moveToBackground()
        assertTrue(waitUntil { "schedule" in backgroundSend.scheduled })

        telemetry.flushAndWaitBlocking()
        assertEquals(listOf("checkout_started"), transport.sentNames)
        assertFalse(backgroundSend.isScheduled)
    }

    @Test
    fun aFailedSendIsHandedOffToWorkManager() {
        val transport = MockTransport().apply { setFailing(true) }
        val backgroundSend = FakeBackgroundSend()
        val telemetry = makeDavy(directory(), transport, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()

        assertEquals(listOf("afterFailure"), backgroundSend.scheduled)
        assertTrue(backgroundSend.isScheduled)
    }

    @Test
    fun aServerRequestedPauseReplacesTheScheduledSend() {
        val transport = MockTransport().apply { respond(503, mapOf("Retry-After" to "3600")) }
        val backgroundSend = FakeBackgroundSend()
        val telemetry = makeDavy(directory(), transport, backgroundSend = backgroundSend).tracked()

        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()

        assertEquals(listOf("afterPause"), backgroundSend.scheduled)
        // The hour the server asked for, lengthened by up to 10% at random.
        val delay = backgroundSend.pauseDelayMillis!!
        assertTrue("$delay", delay in 3_590_000L..3_960_000L)
    }

    @Test
    fun afterAFailedSendNewEventsWaitForWorkManagerUnlessFlushed() {
        val transport = MockTransport().apply { setFailing(true) }
        val telemetry = makeDavy(directory(), transport, batchSize = 2, backgroundSend = FakeBackgroundSend()).tracked()
        telemetry.log(Event.Breadcrumb("event_0"))
        telemetry.flushAndWaitBlocking()
        transport.setFailing(false)

        // A full batch would normally be sent straight away.
        telemetry.log(Event.Breadcrumb("event_1"))
        telemetry.debugSnapshotBlocking()
        assertEquals(1, transport.attempts)

        telemetry.flushAndWaitBlocking()
        assertEquals(listOf("event_0", "event_1"), transport.sentNames)
    }

    @Test
    fun theWorkerReportsFailuresSoWorkManagerRetries() {
        val transport = MockTransport().apply { setFailing(true) }
        val telemetry = makeDavy(directory(), transport, backgroundSend = FakeBackgroundSend()).tracked()
        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()

        // Sends even though the last send failed, since WorkManager decided when to retry.
        assertTrue(telemetry.sendFromWorkerBlocking())
        assertEquals(2, transport.attempts)

        transport.setFailing(false)
        assertFalse(telemetry.sendFromWorkerBlocking())
        assertEquals(listOf("checkout_started"), transport.sentNames)
    }

    @Test
    fun theWorkerRespectsAServerRequestedPause() {
        val transport = MockTransport().apply { respond(503, mapOf("Retry-After" to "3600")) }
        val telemetry = makeDavy(directory(), transport, backgroundSend = FakeBackgroundSend()).tracked()
        telemetry.log(Event.Breadcrumb("checkout_started"))
        telemetry.flushAndWaitBlocking()
        transport.respond(200)

        assertFalse(telemetry.sendFromWorkerBlocking())
        assertEquals(1, transport.attempts)
    }

    @Test
    fun stoppingCancelsTheScheduledSend() {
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

        assertTrue("${backgroundSend.scheduled}", backgroundSend.scheduled.isEmpty())
    }

    @Test
    fun theWorkerFindsTheOpenInstance() {
        val telemetry = makeDavy(directory(), MockTransport())
        assertSame(telemetry, Davy.liveInstance())

        telemetry.close()

        assertNull(Davy.liveInstance())
    }
}
