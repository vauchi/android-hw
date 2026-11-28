// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Looper
import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.DirectFrame
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — compose owned direct native phases.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class NativeDirectSessionTest {
    private val tools = DirectNativeTestTools()
    private val received = mutableListOf<ByteArray>()
    private val failures = mutableListOf<DirectFailure>()
    private val cleanup = AtomicBoolean()
    private val sessions = mutableListOf<NativeDirectSession>()

    private fun session(
        initiator: Boolean = true,
        browse: UInt = 0u,
        io: UInt = 1000u,
    ): NativeDirectSession {
        val request =
            NativeDirectRequest.from(
                Command.DirectSend(
                    DirectEndpoint(browse, "supplied.example", io, 0u, "_prepared._tcp.local."),
                    initiator,
                    listOf(7u, 8u),
                ),
            )
        return NativeDirectSession(
            request,
            tools,
            object : DirectCallbacks {
                override fun received(bytes: ByteArray) {
                    received.add(bytes)
                }

                override fun failed(reason: DirectFailure) {
                    failures.add(reason)
                }
            },
            DirectCleanupSignal { cleanup.set(true) },
        ).also(sessions::add)
    }

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    @After fun close() {
        sessions.forEach { runCatching { it.close() } }
        tools.close()
        drain()
    }

    @Test fun aZeroBrowseUsesOnlyTheSuppliedFallbackAndSharedCodec() {
        val session = session()
        assertTrue(session.start())
        assertFalse(session.start())
        assertTrue(tools.browsers.isEmpty())
        assertEquals(listOf(1000L), tools.timers.map { it.delay })
        tools.jobs.single().run()
        assertTrue(received.isEmpty())
        drain()
        assertEquals(listOf("supplied.example" to 0), tools.resolutions)
        assertArrayEquals(byteArrayOf(9), received.single())
        assertArrayEquals(byteArrayOf(7, 8), DirectFrame.read(ByteArrayInputStream(tools.output.toByteArray())))
        assertEquals(1, tools.ioCloses)
        assertTrue(tools.timers.all { it.cancelled })
    }

    @Test fun responderAdvertisesItsActualBoundPortAndUsesTheResponderCodecRole() {
        assertTrue(session(initiator = false).start())
        tools.jobs.single().run()
        drain()
        assertEquals(1, tools.advertisedPorts.size)
        assertTrue(tools.advertisedPorts.single() in 1..65535)
        assertTrue(tools.resolutions.isEmpty())
        assertArrayEquals(byteArrayOf(9), received.single())
        assertArrayEquals(byteArrayOf(7, 8), DirectFrame.read(ByteArrayInputStream(tools.output.toByteArray())))
        assertEquals(1, tools.advertisers.single().closes)
    }

    @Test fun resolvedEndpointSkipsFallbackAndStopsDiscoveryBeforeConnecting() {
        assertTrue(session(browse = 17u).start())
        val browser = tools.browsers.single()
        assertEquals(listOf(17L), tools.timers.map { it.delay })
        browser.callbacks!!.resolved(DirectNsdEndpoint(tools.address, null))
        assertEquals(1, browser.closes)
        tools.jobs.single().run()
        drain()
        assertTrue(tools.resolutions.isEmpty())
        assertArrayEquals(byteArrayOf(9), received.single())
    }

    @Test fun browseDeadlineChoosesFreshFallbackOnceAndFencesLateResults() {
        assertTrue(session(browse = 17u).start())
        val browser = tools.browsers.single()
        val timer = tools.timers.single()
        timer.fire()
        timer.fire()
        browser.callbacks!!.resolved(DirectNsdEndpoint(tools.address, null))
        assertEquals(1, tools.jobs.size)
        assertEquals(1, browser.closes)
        tools.jobs.single().run()
        drain()
        assertEquals(1, tools.resolutions.size)
        assertEquals(1, received.size)
    }

    @Test fun ordinaryDiscoveryFailureUsesFallbackWhileCapacityIsTerminal() {
        assertTrue(session(browse = 17u).start())
        tools.browsers
            .single()
            .callbacks!!
            .failure(DirectDiscoveryFailure.Io)
        tools.jobs.single().run()
        drain()
        assertEquals(1, received.size)
        assertTrue(session(browse = 17u).start())
        tools.browsers
            .last()
            .callbacks!!
            .failure(DirectDiscoveryFailure.Capacity)
        drain()
        assertEquals(listOf(DirectFailure.Capacity), failures)
        assertEquals(1, tools.jobs.size)
    }

    @Test fun connectionDeadlineCancelsQueuedWorkBeforeNativeLookup() {
        assertTrue(session().start())
        val job = tools.jobs.single()
        tools.timers.single().fire()
        job.run()
        drain()
        assertTrue(job.cancelled)
        assertTrue(tools.resolutions.isEmpty())
        assertEquals(listOf(DirectFailure.Timeout), failures)
        assertTrue(received.isEmpty())
    }

    @Test fun elapsedQueueTimePreventsLookupEvenIfTheMainTimerHasNotRun() {
        assertTrue(session().start())
        tools.now = 1000000000L
        tools.jobs.single().run()
        drain()
        assertTrue(tools.resolutions.isEmpty())
        assertEquals(listOf(DirectFailure.Timeout), failures)
    }

    @Test fun lookupThatReturnsAfterDeadlineCannotAttemptAConnection() {
        tools.onResolve = { tools.now = 1000000000L }
        assertTrue(session().start())
        tools.jobs.single().run()
        drain()
        assertEquals(-1L, tools.preparedIo)
        assertEquals(listOf(DirectFailure.Timeout), failures)
        assertTrue(received.isEmpty())
    }

    @Test fun staleConnectionTimerCannotCancelTheFollowingIoPhase() {
        assertTrue(session().start())
        val timer = tools.timers.single()
        tools.now = 700000000L
        tools.onRead = { timer.fire() }
        tools.jobs.single().run()
        drain()
        assertEquals(1000L, tools.preparedIo)
        assertArrayEquals(byteArrayOf(9), received.single())
        assertTrue(failures.isEmpty())
    }

    @Test fun closeFencesStartQueuedWorkAndPendingDelivery() {
        val unstarted = session()
        unstarted.close()
        assertFalse(unstarted.start())
        assertTrue(tools.jobs.isEmpty())
        val active = session()
        assertTrue(active.start())
        tools.jobs.single().run()
        active.close()
        drain()
        assertTrue(received.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun workerCapacityFailureClosesTimersAndReportsAFixedReason() {
        tools.capacity = true
        assertTrue(session().start())
        drain()
        assertEquals(listOf(DirectFailure.Capacity), failures)
        assertTrue(tools.timers.all { it.cancelled })
        assertTrue(tools.resolutions.isEmpty())
    }

    @Test fun aZeroConnectionBudgetCannotEnqueueOrAcquireNativeWork() {
        assertTrue(session(io = 0u).start())
        assertEquals(0, tools.connections)
        assertEquals(0, tools.jobs.size)
        assertEquals(0, tools.timers.size)
        drain()
        assertEquals(listOf(DirectFailure.Timeout), failures)
        assertTrue(received.isEmpty())
    }

    @Test fun nativeLookupExceptionsNeverReachTheHostAsRawMessages() {
        tools.onResolve = { throw IOException("private endpoint") }
        assertTrue(session().start())
        tools.jobs.single().run()
        drain()
        assertEquals(listOf(DirectFailure.Io), failures)
        assertTrue(received.isEmpty())
    }

    @Test fun malformedSdkFramesCloseNativeIoWithoutPublishingPayload() {
        tools.incoming = byteArrayOf(1, 2, 3)
        assertTrue(session().start())
        tools.jobs.single().run()
        drain()
        assertEquals(listOf(DirectFailure.Io), failures)
        assertEquals(1, tools.ioCloses)
        assertTrue(received.isEmpty())
    }

    @Test fun failedIoCleanupOverridesSuccessAndRemainsVisibleOnClose() {
        tools.ioFailsClose = true
        val session = session()
        assertTrue(session.start())
        tools.jobs.single().run()
        drain()
        assertEquals(listOf(DirectFailure.Cleanup), failures)
        assertTrue(cleanup.get())
        assertTrue(received.isEmpty())
        assertThrows(DirectSessionCleanupException::class.java) { session.close() }
    }

    @Test fun failedBrowserCleanupCannotStartFallbackWork() {
        val session = session(browse = 17u)
        assertTrue(session.start())
        val browser = tools.browsers.single()
        browser.closeFails = true
        tools.timers.single().fire()
        drain()
        assertTrue(tools.jobs.isEmpty())
        assertTrue(cleanup.get())
        assertEquals(listOf(DirectFailure.Cleanup), failures)
        assertThrows(DirectSessionCleanupException::class.java) { session.close() }
    }

    @Test fun closeCannotReportCleanWhileDetachedNativeCleanupIsStillRunning() {
        val session = session()
        assertTrue(session.start())
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        tools.onIoClose = {
            closing.countDown()
            release.await()
        }
        val worker = FutureTask { tools.jobs.single().run() }
        val close = FutureTask { session.close() }
        Thread(worker).start()
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            Thread(close).start()
            assertThrows(TimeoutException::class.java) { close.get(100, TimeUnit.MILLISECONDS) }
        } finally {
            release.countDown()
            worker.get(2, TimeUnit.SECONDS)
            close.get(2, TimeUnit.SECONDS)
        }
        drain()
        assertEquals(1, tools.ioCloses)
        assertTrue(received.isEmpty())
    }

    @Test fun cancellationDuringFallbackLookupCannotConnectOrPublish() {
        val session = session()
        tools.onResolve = { session.close() }
        assertTrue(session.start())
        tools.jobs.single().run()
        drain()
        assertEquals(-1L, tools.preparedIo)
        assertTrue(received.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun lateBrowserAndTimerAcquisitionsCloseWithoutStartingNativeWork() {
        val first = session(browse = 17u)
        tools.onBrowser = { first.close() }
        assertTrue(first.start())
        assertEquals(0, tools.browsers.single().starts)
        assertEquals(1, tools.browsers.single().closes)
        tools.onBrowser = null
        val second = session()
        tools.onSchedule = { second.close() }
        assertTrue(second.start())
        assertTrue(tools.timers.single().cancelled)
        assertTrue(tools.jobs.isEmpty())
        drain()
        assertTrue(received.isEmpty())
    }

    @Test fun lateAdvertiserAcquisitionCannotReopenTheClosedListener() {
        val session = session(initiator = false)
        tools.onAdvertise = { session.close() }
        assertTrue(session.start())
        tools.jobs.single().run()
        assertEquals(0, tools.advertisers.single().starts)
        assertEquals(1, tools.advertisers.single().closes)
        drain()
        assertTrue(received.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun immediateWorkerCompletionCannotLoseItsPendingSuccessfulResult() {
        tools.onSubmit = { it.run() }
        assertTrue(session().start())
        drain()
        assertArrayEquals(byteArrayOf(9), received.single())
        assertTrue(tools.jobs.single().cancelled)
        assertTrue(failures.isEmpty())
    }

    @Test fun recursiveCloseDuringNativeCleanupFailsClosedWithoutWaitingForItself() {
        val session = session()
        tools.onIoClose = { session.close() }
        assertTrue(session.start())
        tools.jobs.single().run()
        drain()
        assertTrue(cleanup.get())
        assertEquals(emptyList<DirectFailure>(), failures)
        assertTrue(received.isEmpty())
        assertThrows(DirectSessionCleanupException::class.java) { session.close() }
    }

    @Test fun concurrentCloseObservesDetachedCleanupFailureBeforeReturning() {
        val session = session()
        assertTrue(session.start())
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        tools.ioFailsClose = true
        tools.onIoClose = {
            closing.countDown()
            release.await()
        }
        val worker = FutureTask { tools.jobs.single().run() }
        val close = FutureTask { session.close() }
        Thread(worker).start()
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            Thread(close).start()
            assertThrows(TimeoutException::class.java) { close.get(100, TimeUnit.MILLISECONDS) }
        } finally {
            release.countDown()
            worker.get(2, TimeUnit.SECONDS)
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { close.get(2, TimeUnit.SECONDS) }
            assertTrue(error.cause is DirectSessionCleanupException)
        }
        drain()
        assertTrue(cleanup.get())
        assertEquals(emptyList<ByteArray>(), received)
        assertThrows(DirectSessionCleanupException::class.java) { session.close() }
    }

    @Test fun initiatorExchangesActualLoopbackFramesWithThePublishedSdkPeer() {
        tools.nativeIo = true
        val executor = Executors.newSingleThreadExecutor()
        try {
            val peer =
                executor.submit<ByteArray> {
                    tools.server.accept().use { channel ->
                        channel.socket().soTimeout = 3000
                        DirectFrame.exchange(channel.socket().getInputStream(), channel.socket().getOutputStream(), byteArrayOf(9), false)
                    }
                }
            assertTrue(session(io = 5000u).start())
            tools.jobs.single().run()
            drain()
            assertArrayEquals(byteArrayOf(7, 8), peer.get(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(9), received.single())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun responderExchangesActualLoopbackFramesWithThePublishedSdkPeer() {
        tools.nativeIo = true
        val executor = Executors.newSingleThreadExecutor()
        var peer: java.util.concurrent.Future<ByteArray>? = null
        tools.onAdvertise = { advertiser ->
            advertiser.onStart = {
                val port = tools.advertisedPorts.single()
                peer =
                    executor.submit<ByteArray> {
                        SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use { channel ->
                            channel.socket().soTimeout = 3000
                            DirectFrame.exchange(
                                channel.socket().getInputStream(),
                                channel.socket().getOutputStream(),
                                byteArrayOf(9),
                                true,
                            )
                        }
                    }
            }
        }
        try {
            assertTrue(session(initiator = false, io = 5000u).start())
            tools.jobs.single().run()
            drain()
            assertArrayEquals(byteArrayOf(7, 8), requireNotNull(peer).get(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(9), received.single())
        } finally {
            executor.shutdownNow()
        }
    }
}
