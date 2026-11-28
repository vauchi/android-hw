// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import app.vauchi.contract.DirectFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// Feature: contact_exchange.feature @exchange — cancellable native TCP framing I/O.
class DirectTcpIoTest {
    private fun pair(smallBuffers: Boolean = false): Pair<SocketChannel, SocketChannel> =
        ServerSocketChannel.open().use { server ->
            if (smallBuffers) server.setOption(StandardSocketOptions.SO_RCVBUF, 1024)
            server.bind(InetSocketAddress("127.0.0.1", 0))
            val client = SocketChannel.open(server.localAddress)
            if (smallBuffers) client.setOption(StandardSocketOptions.SO_SNDBUF, 1024)
            client to server.accept()
        }

    @Test fun exchangesSharedSdkFramesInBothNativeRoles() {
        for (initiator in listOf(true, false)) {
            val (client, peer) = pair()
            val executor = Executors.newSingleThreadExecutor()
            try {
                peer.use {
                    val theirs =
                        executor.submit<ByteArray> {
                            DirectFrame.exchange(
                                peer.socket().getInputStream(),
                                peer.socket().getOutputStream(),
                                byteArrayOf(9, 8),
                                !initiator,
                            )
                        }
                    DirectTcpIo.attach(client, 5000).use { io ->
                        assertArrayEquals(byteArrayOf(9, 8), DirectFrame.exchange(io.input, io.output, byteArrayOf(4, 5), initiator))
                    }
                    assertArrayEquals(byteArrayOf(4, 5), theirs.get(5, TimeUnit.SECONDS))
                }
                assertFalse(client.isOpen)
            } finally {
                client.close()
                peer.close()
                executor.shutdownNow()
            }
        }
    }

    @Test fun readPhaseDeadlineDoesNotResetForEachFragment() {
        val (client, peer) = pair()
        peer.use {
            peer.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
            val now = AtomicLong()
            DirectTcpIo.attach(client, 1, now::get).use { io ->
                assertEquals(1, io.input.read())
                now.set(600000)
                assertEquals(2, io.input.read())
                now.set(1000000)
                assertEquals("direct_io_timeout", assertThrows(SocketTimeoutException::class.java) { io.input.read() }.message)
                assertFalse(client.isOpen)
            }
        }
    }

    @Test fun readAndWritePhasesEachReceiveTheSuppliedBudget() {
        val (client, peer) = pair()
        peer.use {
            peer.write(ByteBuffer.wrap(byteArrayOf(8, 9)))
            val now = AtomicLong()
            DirectTcpIo.attach(client, 1, now::get).use { io ->
                io.output.write(3)
                now.set(900000)
                io.output.write(4)
                now.set(1100000)
                assertEquals(8, io.input.read())
                now.set(2000000)
                assertEquals(9, io.input.read())
                now.set(2100000)
                assertThrows(SocketTimeoutException::class.java) { io.input.read() }
            }
        }
    }

    @Test fun zeroDeadlineNeverBecomesAnInfiniteNativeWait() {
        val (client, peer) = pair()
        peer.use {
            DirectTcpIo.attach(client, 0).use { io ->
                assertThrows(SocketTimeoutException::class.java) { io.input.read() }
                assertFalse(client.isOpen)
            }
        }
    }

    @Test fun maximumUnsignedDeadlineWorksAndMonotonicWrapDoesNotExpireEarly() {
        val (client, peer) = pair()
        peer.use {
            peer.write(ByteBuffer.wrap(byteArrayOf(1, 2)))
            val now = AtomicLong(Long.MAX_VALUE - 500000)
            DirectTcpIo.attach(client, 4294967295L, now::get).use { io ->
                assertEquals(1, io.input.read())
                now.addAndGet(1000000)
                assertEquals(2, io.input.read())
            }
        }
    }

    @Test fun aStalledReadHonorsItsNativeDeadline() {
        val (client, peer) = pair()
        peer.use {
            DirectTcpIo.attach(client, 25).use { io ->
                assertEquals("direct_io_timeout", assertThrows(SocketTimeoutException::class.java) { io.input.read() }.message)
                assertFalse(client.isOpen)
            }
        }
    }

    @Test fun aStalledWriteCannotOutliveItsDeadline() {
        val (client, peer) = pair(smallBuffers = true)
        peer.use {
            DirectTcpIo.attach(client, 100).use { io ->
                val payload = ByteArray(8 * 1024 * 1024) { 7 }
                assertEquals("direct_io_timeout", assertThrows(SocketTimeoutException::class.java) { io.output.write(payload) }.message)
                assertFalse(client.isOpen)
                peer.configureBlocking(false)
                val received = peer.read(ByteBuffer.allocate(65536))
                assertTrue("a partial native write occurred", received > 0 && received < payload.size)
            }
        }
    }

    @Test fun closeWakesBlockedNativeIoAndFencesLaterStreamCalls() {
        val (client, peer) = pair()
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val io =
            DirectTcpIo.attach(client, 4294967295L) {
                entered.countDown()
                System.nanoTime()
            }
        try {
            val result =
                executor.submit<Exception?> {
                    try {
                        io.input.read()
                        null
                    } catch (error: Exception) {
                        error
                    }
                }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            io.close()
            val error = result.get(2, TimeUnit.SECONDS)
            assertTrue(error is IOException)
            assertEquals("direct_io_closed", error!!.message)
            assertThrows(IOException::class.java) { io.output.write(1) }
            io.close()
            assertFalse(client.isOpen)
        } finally {
            io.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test fun invalidTimeoutIsRejectedBeforeTakingTheCallersChannel() {
        val (client, peer) = pair()
        try {
            for (timeout in listOf(-1L, 4294967296L)) {
                assertThrows(IllegalArgumentException::class.java) { DirectTcpIo.attach(client, timeout) }
                assertTrue(client.isOpen)
            }
        } finally {
            client.close()
            peer.close()
        }
    }
}
