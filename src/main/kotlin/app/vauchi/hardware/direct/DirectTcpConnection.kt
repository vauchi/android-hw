// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/** The host adopts this owner before starting one native connect or listen/accept. */
internal class DirectTcpConnection(
    private val nanoTime: () -> Long = System::nanoTime,
    private val attach: (SocketChannel, Long, () -> Long) -> DirectTcpDuplex = { socket, timeout, clock ->
        DirectTcpIo.attach(socket, timeout, clock)
    },
) : AutoCloseable {
    private enum class Mode { New, Listening, Connecting, Accepting, Active }

    private class Closed : IOException("direct_io_closed")

    private val guard = Any()
    private var mode = Mode.New
    private var closed = false
    private var cleanupFailed = false
    private var socket: SocketChannel? = null
    private var server: ServerSocketChannel? = null
    private var selector: Selector? = null
    private var selection: SelectionKey? = null
    private var duplex: DirectTcpDuplex? = null

    fun listen(port: Int): Int {
        require(port in 0..65535) { "direct_port_invalid" }
        claim(Mode.New, Mode.Listening)
        return attempt {
            synchronized(guard) {
                requireOpen()
                val listener = ServerSocketChannel.open()
                server = listener
                listener.configureBlocking(false)
                listener.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                listener.bind(InetSocketAddress(port))
                val wait = Selector.open()
                selector = wait
                selection = listener.register(wait, SelectionKey.OP_ACCEPT)
                (listener.localAddress as InetSocketAddress).port
            }
        }
    }

    fun accept(
        timeoutMillis: Long,
        ioTimeoutMillis: Long = timeoutMillis,
    ): DirectTcpDuplex {
        require(ioTimeoutMillis in 0..4294967295L) { "direct_timeout_invalid" }
        val deadline = DirectIoDeadline(timeoutMillis, nanoTime)
        claim(Mode.Listening, Mode.Accepting)
        return attempt {
            val (listener, wait, key) =
                synchronized(guard) {
                    requireOpen()
                    Triple(requireNotNull(server), requireNotNull(selector), requireNotNull(selection))
                }
            var accepted: SocketChannel? = null
            while (accepted == null) {
                deadline.remainingNanos()
                accepted = listener.accept()
                if (accepted == null) deadline.await(wait, key, SelectionKey.OP_ACCEPT)
            }
            synchronized(guard) {
                if (closed) {
                    if (!release(accepted)) cleanupFailed = true
                    requireOpen()
                }
                socket = accepted
            }
            deadline.remainingNanos()
            finish(accepted, ioTimeoutMillis)
        }
    }

    fun connect(
        address: InetSocketAddress,
        timeoutMillis: Long,
        ioTimeoutMillis: Long = timeoutMillis,
        bind: (SocketChannel) -> Unit = {},
    ): DirectTcpDuplex {
        require(ioTimeoutMillis in 0..4294967295L) { "direct_timeout_invalid" }
        require(!address.isUnresolved) { "direct_address_unresolved" }
        val deadline = DirectIoDeadline(timeoutMillis, nanoTime)
        claim(Mode.New, Mode.Connecting)
        return attempt {
            val (channel, wait, key) =
                synchronized(guard) {
                    requireOpen()
                    val channel = SocketChannel.open()
                    socket = channel
                    channel.configureBlocking(false)
                    val wait = Selector.open()
                    selector = wait
                    val key = channel.register(wait, 0)
                    selection = key
                    Triple(channel, wait, key)
                }
            deadline.remainingNanos()
            bind(channel)
            deadline.remainingNanos()
            if (!channel.connect(address)) {
                do {
                    deadline.await(wait, key, SelectionKey.OP_CONNECT)
                    deadline.remainingNanos()
                } while (!channel.finishConnect())
            }
            deadline.remainingNanos()
            finish(channel, ioTimeoutMillis)
        }
    }

    private fun finish(
        channel: SocketChannel,
        timeoutMillis: Long,
    ): DirectTcpDuplex {
        synchronized(guard) {
            requireOpen()
            val previous = selector.also { selector = null }
            selection = null
            val listener = server.also { server = null }
            if (!release(previous, listener)) {
                cleanupFailed = true
                throw DirectTcpCleanupException()
            }
            check(socket === channel) { "direct_socket_unowned" }
            socket = null
        }
        val candidate = attach(channel, timeoutMillis, nanoTime)
        synchronized(guard) {
            if (closed) {
                if (!release(candidate)) cleanupFailed = true
                requireOpen()
            }
            duplex = candidate
            mode = Mode.Active
        }
        return candidate
    }

    private fun claim(
        expected: Mode,
        next: Mode,
    ) = synchronized(guard) {
        requireOpen()
        if (mode != expected) throw IOException("direct_tcp_busy")
        mode = next
    }

    private fun requireOpen() {
        if (cleanupFailed) throw DirectTcpCleanupException()
        if (closed) throw Closed()
    }

    private fun <T> attempt(action: () -> T): T =
        try {
            action()
        } catch (error: Exception) {
            val cancelled =
                synchronized(guard) {
                    if (error is DirectTcpCleanupException) cleanupFailed = true
                    closed
                }
            close()
            throw when {
                cancelled || error is Closed -> Closed()
                error is SocketTimeoutException -> SocketTimeoutException("direct_io_timeout")
                error is InterruptedIOException -> InterruptedIOException("direct_io_cancelled")
                error is SecurityException -> SecurityException("direct_permission_denied")
                else -> IOException("direct_connect_failed")
            }
        }

    override fun close() =
        synchronized(guard) {
            if (!closed) {
                closed = true
                val io = duplex.also { duplex = null }
                val channel = socket.also { socket = null }
                val listener = server.also { server = null }
                val wait = selector.also { selector = null }
                selection = null
                try {
                    wait?.wakeup()
                } catch (_: Exception) {
                    cleanupFailed = true
                }
                if (!release(io, channel, listener, wait)) cleanupFailed = true
            }
            if (cleanupFailed) throw DirectTcpCleanupException()
        }

    private companion object {
        fun release(vararg resources: AutoCloseable?): Boolean {
            var clean = true
            for (resource in resources) {
                try {
                    resource?.close()
                } catch (_: Exception) {
                    clean = false
                }
            }
            return clean
        }
    }
}
