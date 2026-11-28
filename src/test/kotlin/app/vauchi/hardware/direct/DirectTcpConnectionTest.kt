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
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_exchange.feature @exchange — own native TCP acquisition and cancellation.
class DirectTcpConnectionTest {
    private fun server(): ServerSocketChannel = ServerSocketChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    @Test fun connectionTimeRemainingDoesNotReplaceThePreparedIoBudget() {
        server().use { server ->
            var prepared = -1L
            DirectTcpConnection(attach = { channel, timeout, clock ->
                prepared = timeout
                DirectTcpIo.attach(channel, timeout, clock)
            }).use { connection ->
                connection.connect(server.localAddress as InetSocketAddress, 5000, ioTimeoutMillis = 4294967295L)
                server.accept().use { assertEquals(4294967295L, prepared) }
            }
        }
    }

    @Test fun aBoundedAcceptCanStartWithThePreparedZeroIoDeadline() {
        DirectTcpConnection().use { connection ->
            val port = connection.listen(0)
            SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use {
                val io = connection.accept(5000, ioTimeoutMillis = 0)
                assertEquals("direct_io_timeout", assertThrows(SocketTimeoutException::class.java) { io.input.read() }.message)
            }
        }
    }

    @Test fun anInvalidIoBudgetCannotConsumeTheOwnedListener() {
        DirectTcpConnection().use { connection ->
            val port = connection.listen(0)
            assertThrows(IllegalArgumentException::class.java) { connection.accept(1, ioTimeoutMillis = -1) }
            SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use {
                connection.accept(5000)
            }
        }
    }

    @Test fun connectsAndTransfersTheOwnedStreamsToTheSharedCodec() {
        server().use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer =
                    executor.submit<ByteArray> {
                        server.accept().use { socket ->
                            DirectFrame.exchange(socket.socket().getInputStream(), socket.socket().getOutputStream(), byteArrayOf(9), false)
                        }
                    }
                DirectTcpConnection().use { connection ->
                    val io = connection.connect(server.localAddress as InetSocketAddress, 5000)
                    assertArrayEquals(byteArrayOf(9), DirectFrame.exchange(io.input, io.output, byteArrayOf(3), true))
                }
                assertArrayEquals(byteArrayOf(3), peer.get(5, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun listenerReportsItsActualPortAndAcceptsOnePeer() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            DirectTcpConnection().use { connection ->
                val port = connection.listen(0)
                assertTrue(port in 1..65535)
                val peer =
                    executor.submit<ByteArray> {
                        SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use { socket ->
                            DirectFrame.exchange(socket.socket().getInputStream(), socket.socket().getOutputStream(), byteArrayOf(8), true)
                        }
                    }
                val io = connection.accept(5000)
                assertArrayEquals(byteArrayOf(8), DirectFrame.exchange(io.input, io.output, byteArrayOf(4), false))
                assertArrayEquals(byteArrayOf(4), peer.get(5, TimeUnit.SECONDS))
                assertThrows(IOException::class.java) { connection.accept(1) }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun acceptDeadlineClosesTheListenerAndRefusesReacquisition() {
        val connection = DirectTcpConnection()
        connection.listen(0)
        assertEquals("direct_io_timeout", assertThrows(SocketTimeoutException::class.java) { connection.accept(25) }.message)
        assertThrows(IOException::class.java) { connection.listen(0) }
        connection.close()
    }

    @Test fun cancellationWakesAnAcceptWithTheMaximumUnsignedDeadline() {
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val connection =
            DirectTcpConnection(nanoTime = {
                entered.countDown()
                System.nanoTime()
            })
        try {
            connection.listen(0)
            val result =
                executor.submit<Exception?> {
                    try {
                        connection.accept(4294967295L)
                        null
                    } catch (error: Exception) {
                        error
                    }
                }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            connection.close()
            val error = result.get(2, TimeUnit.SECONDS)
            assertTrue(error is IOException)
            assertEquals("direct_io_closed", error!!.message)
            connection.close()
        } finally {
            connection.close()
            executor.shutdownNow()
        }
    }

    @Test fun zeroConnectDeadlineDoesNotOpenAPeerConnection() {
        server().use { server ->
            server.configureBlocking(false)
            DirectTcpConnection().use { connection ->
                assertThrows(SocketTimeoutException::class.java) { connection.connect(server.localAddress as InetSocketAddress, 0) }
                assertEquals(null, server.accept())
            }
        }
    }

    @Test fun invalidArgumentsDoNotTakeOrDestroyNativeResources() {
        DirectTcpConnection().use { connection ->
            assertThrows(IllegalArgumentException::class.java) { connection.listen(-1) }
            assertThrows(
                IllegalArgumentException::class.java,
            ) { connection.connect(InetSocketAddress.createUnresolved("private.invalid", 1), 1) }
            assertTrue(connection.listen(0) > 0)
            assertThrows(IllegalArgumentException::class.java) { connection.accept(4294967296L) }
            assertThrows(IllegalArgumentException::class.java) { connection.accept(-1) }
        }
    }

    @Test fun anotherConnectCannotReplaceTheCurrentNativeStreams() {
        server().use { server ->
            DirectTcpConnection().use { connection ->
                val io = connection.connect(server.localAddress as InetSocketAddress, 5000)
                server.accept().use { peer ->
                    assertThrows(IOException::class.java) { connection.connect(server.localAddress as InetSocketAddress, 5000) }
                    peer.write(ByteBuffer.wrap(byteArrayOf(6)))
                    assertEquals(6, io.input.read())
                }
            }
        }
    }

    @Test fun refusedConnectionErrorsContainNoEndpointDetails() {
        val address = server().use { it.localAddress as InetSocketAddress }
        DirectTcpConnection().use { connection ->
            assertEquals("direct_connect_failed", assertThrows(IOException::class.java) { connection.connect(address, 5000) }.message)
            assertThrows(IOException::class.java) { connection.connect(address, 1) }
        }
    }

    private fun lateAttachment(failCleanup: Boolean): Pair<DirectTcpConnection, () -> Int> {
        var closes = 0
        lateinit var connection: DirectTcpConnection
        connection =
            DirectTcpConnection(attach = { socket, timeout, clock ->
                val native = DirectTcpIo.attach(socket, timeout, clock)
                connection.close()
                object : DirectTcpDuplex {
                    override val input = native.input
                    override val output = native.output

                    override fun close() {
                        closes++
                        native.close()
                        if (failCleanup) throw IOException("private native state")
                    }
                }
            })
        return connection to { closes }
    }

    @Test fun aDuplexReturnedAfterCancellationIsClosedWithoutAdoption() {
        val (connection, closes) = lateAttachment(false)
        server().use { server ->
            assertEquals(
                "direct_io_closed",
                assertThrows(IOException::class.java) {
                    connection.connect(server.localAddress as InetSocketAddress, 5000)
                }.message,
            )
            connection.close()
            assertEquals(1, closes())
        }
    }

    @Test fun failedLateCleanupRemainsObservableAndIsNotRepeated() {
        val (connection, closes) = lateAttachment(true)
        server().use { server ->
            assertThrows(DirectTcpCleanupException::class.java) { connection.connect(server.localAddress as InetSocketAddress, 5000) }
            assertThrows(DirectTcpCleanupException::class.java) { connection.close() }
            assertEquals(1, closes())
        }
    }

    @Test fun attachmentFailureIsSanitizedAfterItsChannelHasBeenReleased() {
        val connection =
            DirectTcpConnection(attach = { socket, _, _ ->
                socket.close()
                throw IOException("private peer endpoint and state")
            })
        server().use { server ->
            assertEquals(
                "direct_connect_failed",
                assertThrows(IOException::class.java) {
                    connection.connect(server.localAddress as InetSocketAddress, 5000)
                }.message,
            )
            connection.close()
        }
    }

    @Test fun socketBindingRunsBeforeConnectionAndKeepsTheNativeStreamsUsable() {
        server().use { server ->
            DirectTcpConnection().use { connection ->
                var bound = false
                val io =
                    connection.connect(server.localAddress as InetSocketAddress, 5000) { socket ->
                        assertFalse(socket.isConnected)
                        bound = true
                    }
                assertTrue(bound)
                server.accept().use { peer ->
                    peer.write(ByteBuffer.wrap(byteArrayOf(7)))
                    assertEquals(7, io.input.read())
                }
            }
        }
    }

    @Test fun cancellationDuringSocketBindingCannotStartAnUnownedConnection() {
        server().use { server ->
            server.configureBlocking(false)
            DirectTcpConnection().use { connection ->
                assertEquals(
                    "direct_io_closed",
                    assertThrows(IOException::class.java) {
                        connection.connect(server.localAddress as InetSocketAddress, 5000) { connection.close() }
                    }.message,
                )
                assertEquals(null, server.accept())
            }
        }
    }

    @Test fun deniedSocketBindingIsSanitizedAndClosesTheAttempt() {
        server().use { server ->
            DirectTcpConnection().use { connection ->
                assertEquals(
                    "direct_permission_denied",
                    assertThrows(SecurityException::class.java) {
                        connection.connect(
                            server.localAddress as InetSocketAddress,
                            5000,
                        ) { throw SecurityException("private network state") }
                    }.message,
                )
                assertThrows(IOException::class.java) { connection.connect(server.localAddress as InetSocketAddress, 1) }
            }
        }
    }
}
