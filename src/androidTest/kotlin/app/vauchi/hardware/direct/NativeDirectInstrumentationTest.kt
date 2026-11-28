// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.vauchi.contract.Command
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.DirectFrame
import app.vauchi.contract.Event
import app.vauchi.hardware.probe.HardwareProbeActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_exchange.feature @exchange — isolated real Android direct transport acceptance.
@RunWith(AndroidJUnit4::class)
class NativeDirectInstrumentationTest {
    private fun command(
        port: Int,
        timeout: UInt = 5000u,
    ) = Command.DirectSend(
        DirectEndpoint(
            browseTimeoutMs = 0u,
            fallbackHost = "127.0.0.1",
            ioTimeoutMs = timeout,
            port = port.toUShort(),
            serviceType = "_vauchi-instrumentation._tcp.",
        ),
        true,
        listOf(7u, 8u),
    )

    private fun server() = ServerSocketChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    @Test fun publicOwnerExchangesAnActualSocketFrameWithThePublishedSdkPeer() {
        server().use { listener ->
            val peerExecutor = Executors.newSingleThreadExecutor()
            try {
                val peer =
                    peerExecutor.submit<ByteArray> {
                        listener.accept().use { channel ->
                            channel.socket().soTimeout = 5000
                            DirectFrame.exchange(
                                channel.socket().getInputStream(),
                                channel.socket().getOutputStream(),
                                byteArrayOf(9),
                                false,
                            )
                        }
                    }
                ActivityScenario.launch(HardwareProbeActivity::class.java).use { scenario ->
                    lateinit var host: HardwareProbeActivity
                    scenario.onActivity {
                        host = it
                        assertTrue(host.execute(command((listener.localAddress as InetSocketAddress).port)))
                    }
                    assertEquals(Event.DirectPayloadReceived(listOf(9u)), host.awaitObservation(5000))
                    assertArrayEquals(byteArrayOf(7, 8), peer.get(5, TimeUnit.SECONDS))
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    assertNull(host.pollObservation())
                }
            } finally {
                peerExecutor.shutdownNow()
            }
        }
    }

    @Test fun lateOldOwnerFaultClosesBlockedIoWithoutANativeCompletionCallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = DirectProcessFault()
        val worker = DirectWorker()
        val observations = ArrayBlockingQueue<Event>(1)
        var oldSignal: DirectCleanupSignal? = null
        val old =
            DirectRuntime(
                { _, _, signal ->
                    oldSignal = signal
                    object : DirectSession {
                        override fun start() = true

                        override fun close() = Unit
                    }
                },
                { null },
                state,
            )
        val live =
            DirectRuntime(
                AndroidDirectPlatform(context, ContextCompat.getMainExecutor(context), worker, DirectNsdSlots(), state),
                { factory ->
                    assertEquals(Looper.getMainLooper(), Looper.myLooper())
                    val event = factory()
                    if (event == null) {
                        DeliveryError.Inactive
                    } else if (observations.offer(event)) {
                        null
                    } else {
                        DeliveryError.Full
                    }
                },
                state,
            )
        val peerExecutor = Executors.newSingleThreadExecutor()
        try {
            server().use { listener ->
                val prepared = command((listener.localAddress as InetSocketAddress).port, UInt.MAX_VALUE)
                assertTrue(old.execute(prepared))
                old.close()
                val sent = CountDownLatch(1)
                val peer =
                    peerExecutor.submit<Int> {
                        listener.accept().use { channel ->
                            channel.socket().soTimeout = 5000
                            val input = channel.socket().getInputStream()
                            assertArrayEquals(byteArrayOf(7, 8), DirectFrame.read(input))
                            sent.countDown()
                            input.read()
                        }
                    }
                assertTrue(live.execute(prepared))
                assertTrue("native initiator did not send its frame", sent.await(5, TimeUnit.SECONDS))
                requireNotNull(oldSignal).failed()
                assertEquals(Event.HardwareError("direct_cleanup_failed", "Direct"), observations.poll(5, TimeUnit.SECONDS))
                assertEquals(-1, peer.get(5, TimeUnit.SECONDS).toInt())
                assertTrue(state.isFailed)
            }
        } finally {
            old.close()
            live.close()
            worker.close()
            peerExecutor.shutdownNow()
        }
    }

    @Test fun responderUsesTheNativeAdvertisementAdapterAndExchangesAnActualSocketFrame() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val worker = DirectWorker()
        val state = DirectProcessFault()
        val observations = ArrayBlockingQueue<Event>(1)
        val peerExecutor = Executors.newSingleThreadExecutor()
        var peer: java.util.concurrent.Future<ByteArray>? = null
        val native = AndroidDirectTools(context, ContextCompat.getMainExecutor(context), worker, DirectNsdSlots(), state)
        val tools =
            object : DirectNativeTools by native {
                override fun advertise(
                    request: NativeDirectRequest,
                    port: Int,
                    cleanup: DirectCleanupSignal,
                    onFailure: (DirectDiscoveryFailure) -> Unit,
                ): DirectDiscoverySession {
                    assertTrue(port in 1..65535)
                    val lease = native.advertise(request, port, cleanup, onFailure)
                    peer =
                        peerExecutor.submit<ByteArray> {
                            SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use { channel ->
                                channel.socket().soTimeout = 5000
                                DirectFrame.exchange(
                                    channel.socket().getInputStream(),
                                    channel.socket().getOutputStream(),
                                    byteArrayOf(9),
                                    true,
                                )
                            }
                        }
                    return lease
                }
            }
        val session =
            NativeDirectSession(
                NativeDirectRequest.from(command(0).copy(isInitiator = false)),
                tools,
                object : DirectCallbacks {
                    override fun received(bytes: ByteArray) {
                        assertTrue(observations.offer(Event.DirectPayloadReceived(bytes.map(Byte::toUByte))))
                    }

                    override fun failed(reason: DirectFailure) {
                        assertTrue(observations.offer(Event.HardwareError("native_probe_failed", reason.name)))
                    }
                },
                state,
            )
        try {
            assertTrue(session.start())
            assertEquals(Event.DirectPayloadReceived(listOf(9u)), observations.poll(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(7, 8), requireNotNull(peer).get(5, TimeUnit.SECONDS))
            assertFalse(state.isFailed)
        } finally {
            session.close()
            worker.close()
            peerExecutor.shutdownNow()
        }
    }
}
