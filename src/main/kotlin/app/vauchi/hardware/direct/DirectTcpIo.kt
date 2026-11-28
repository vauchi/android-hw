// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.nio.channels.ClosedSelectorException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel

internal class DirectTcpCleanupException : IllegalStateException("direct_cleanup_failed")

/** One I/O worker owns the streams; close may cancel it from another thread. */
internal class DirectTcpIo private constructor(
    private val channel: SocketChannel,
    private val selector: Selector,
    private val key: SelectionKey,
    timeoutMillis: Long,
    private val nanoTime: () -> Long,
) : AutoCloseable {
    private enum class Phase { None, Read, Write }

    private val closeGuard = Any()

    @Volatile private var closed = false
    private var cleanupFailed = false
    private val budget = timeoutMillis * 1000000L
    private var phase = Phase.None
    private var started = 0L

    val input: InputStream =
        object : InputStream() {
            override fun read(): Int {
                val byte = ByteArray(1)
                return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
            }

            override fun read(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                bounds(bytes, offset, length)
                if (length == 0) return 0
                return io {
                    val buffer = ByteBuffer.wrap(bytes, offset, length)
                    while (true) {
                        remaining(Phase.Read)
                        val count = channel.read(buffer)
                        if (count != 0) return@io count
                        await(Phase.Read, SelectionKey.OP_READ)
                    }
                    @Suppress("UNREACHABLE_CODE") // The loop returns only after data or EOF.
                    -1
                }
            }

            override fun close() = this@DirectTcpIo.close()
        }

    val output: OutputStream =
        object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ) {
                bounds(bytes, offset, length)
                if (length == 0) return
                io {
                    val buffer = ByteBuffer.wrap(bytes, offset, length)
                    while (buffer.hasRemaining()) {
                        remaining(Phase.Write)
                        if (channel.write(buffer) == 0) await(Phase.Write, SelectionKey.OP_WRITE)
                    }
                }
            }

            override fun flush() {
                io { remaining(Phase.Write) }
            }

            override fun close() = this@DirectTcpIo.close()
        }

    private fun remaining(next: Phase): Long {
        if (closed) throw IOException("direct_io_closed")
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("direct_io_cancelled")
        if (phase != next) {
            phase = next
            started = nanoTime()
        }
        // Elapsed subtraction preserves nanoTime's signed wrap, unlike comparing absolute deadlines.
        val remaining = budget - (nanoTime() - started)
        if (remaining <= 0) throw SocketTimeoutException("direct_io_timeout")
        return remaining
    }

    private fun await(
        next: Phase,
        interest: Int,
    ) {
        key.interestOps(interest)
        val nanos = remaining(next)
        // select(0) waits forever; a positive fraction must round up to one millisecond.
        selector.select((nanos + 999999) / 1000000)
        selector.selectedKeys().clear()
    }

    private fun <T> io(action: () -> T): T =
        try {
            action()
        } catch (error: Exception) {
            close()
            throw when (error) {
                is DirectTcpCleanupException -> error
                is SocketTimeoutException -> SocketTimeoutException("direct_io_timeout")
                is InterruptedIOException -> InterruptedIOException("direct_io_cancelled")
                is ClosedChannelException, is ClosedSelectorException, is CancelledKeyException -> IOException("direct_io_closed")
                else -> IOException(if (closed && error.message == "direct_io_closed") "direct_io_closed" else "direct_io_failed")
            }
        }

    override fun close() =
        synchronized(closeGuard) {
            if (!closed) {
                closed = true
                try {
                    selector.wakeup()
                } catch (_: Exception) {
                    cleanupFailed = true
                }
                if (!release(channel, selector)) cleanupFailed = true
            }
            if (cleanupFailed) throw DirectTcpCleanupException()
        }

    companion object {
        /** Validated inputs transfer channel ownership, including failures during selector acquisition. */
        fun attach(
            channel: SocketChannel,
            timeoutMillis: Long,
            nanoTime: () -> Long = System::nanoTime,
        ): DirectTcpIo {
            require(timeoutMillis in 0..4294967295L) { "direct_timeout_invalid" }
            require(channel.isOpen && channel.isConnected) { "direct_channel_unavailable" }
            var selector: Selector? = null
            try {
                selector = Selector.open()
                channel.configureBlocking(false)
                return DirectTcpIo(channel, selector, channel.register(selector, 0), timeoutMillis, nanoTime)
            } catch (error: Exception) {
                if (!release(channel, selector)) throw DirectTcpCleanupException()
                throw error
            }
        }

        private fun bounds(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException("direct_buffer_invalid")
        }

        private fun release(
            channel: SocketChannel,
            selector: Selector?,
        ): Boolean {
            var clean = true
            try {
                channel.close()
            } catch (_: Exception) {
                clean = false
            }
            try {
                selector?.close()
            } catch (_: Exception) {
                clean = false
            }
            return clean
        }
    }
}
