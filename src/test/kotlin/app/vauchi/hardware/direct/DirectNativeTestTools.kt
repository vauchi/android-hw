// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import app.vauchi.contract.DirectFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

internal class DirectNativeTestTools :
    DirectNativeTools,
    AutoCloseable {
    class Timer(
        val delay: Long,
        val action: () -> Unit,
    ) : AutoCloseable {
        var cancelled = false

        override fun close() {
            cancelled = true
        }

        fun fire() = action()
    }

    class Job(
        val owner: WeakReference<DirectWorkerTask>,
    ) : AutoCloseable {
        var cancelled = false

        override fun close() {
            cancelled = true
        }

        fun run() {
            if (!cancelled) owner.get()?.run()
        }
    }

    class Discovery(
        val cleanup: DirectCleanupSignal,
        val callbacks: DirectDiscoveryCallbacks? = null,
    ) : DirectDiscoverySession {
        var starts = 0
        var closes = 0
        var closed = false
        var closeFails = false
        var onStart: (() -> Unit)? = null

        override fun start(): Boolean {
            if (closed) return false
            starts++
            onStart?.invoke()
            return true
        }

        override fun close() {
            if (!closed) {
                closed = true
                closes++
            }
            if (closeFails) throw DirectDiscoveryCleanupException()
        }
    }

    val server = ServerSocketChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    val address get() = server.localAddress as InetSocketAddress
    val timers = mutableListOf<Timer>()
    val jobs = mutableListOf<Job>()
    val browsers = mutableListOf<Discovery>()
    val advertisers = mutableListOf<Discovery>()
    val resolutions = mutableListOf<Pair<String, Int>>()
    val advertisedPorts = mutableListOf<Int>()
    val output = ByteArrayOutputStream()
    private val peers = mutableListOf<SocketChannel>()
    var now = 0L
    var connections = 0
    var ioCloses = 0
    var ioFailsClose = false
    var nativeIo = false
    var capacity = false
    var onResolve: (() -> Unit)? = null
    var onAdvertise: ((Discovery) -> Unit)? = null
    var onBrowser: ((Discovery) -> Unit)? = null
    var onRead: (() -> Unit)? = null
    var onIoClose: (() -> Unit)? = null
    var onSchedule: ((Timer) -> Unit)? = null
    var onSubmit: ((Job) -> Unit)? = null
    var preparedIo = -1L
    var incoming = ByteArrayOutputStream().also { DirectFrame.write(it, byteArrayOf(9)) }.toByteArray()

    override fun nanoTime(): Long = if (nativeIo) System.nanoTime() else now

    override fun connection(): DirectTcpConnection {
        connections++
        return DirectTcpConnection(::nanoTime) { socket, timeout, _ ->
            preparedIo = timeout
            if (nativeIo) return@DirectTcpConnection DirectTcpIo.attach(socket, timeout)
            object : DirectTcpDuplex {
                override val input =
                    object : ByteArrayInputStream(incoming) {
                        override fun read(): Int {
                            onRead?.also { onRead = null }?.invoke()
                            return super.read()
                        }

                        override fun read(
                            bytes: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            onRead?.also { onRead = null }?.invoke()
                            return super.read(bytes, offset, length)
                        }
                    }
                override val output = this@DirectNativeTestTools.output

                override fun close() {
                    ioCloses++
                    socket.close()
                    onIoClose?.invoke()
                    if (ioFailsClose) throw DirectTcpCleanupException()
                }
            }
        }
    }

    override fun submit(owner: WeakReference<DirectWorkerTask>): AutoCloseable? =
        if (capacity) {
            null
        } else {
            Job(owner).also {
                jobs.add(it)
                onSubmit?.invoke(it)
            }
        }

    override fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable =
        Timer(delayMillis, action).also {
            timers.add(it)
            onSchedule?.invoke(it)
        }

    override fun resolve(
        host: String,
        port: Int,
    ): DirectNsdEndpoint {
        resolutions.add(host to port)
        onResolve?.invoke()
        return DirectNsdEndpoint(address, null)
    }

    override fun browse(
        request: NativeDirectRequest,
        cleanup: DirectCleanupSignal,
        callbacks: DirectDiscoveryCallbacks,
    ): DirectDiscoverySession =
        Discovery(cleanup, callbacks).also {
            browsers.add(it)
            onBrowser?.invoke(it)
        }

    override fun advertise(
        request: NativeDirectRequest,
        port: Int,
        cleanup: DirectCleanupSignal,
        onFailure: (DirectDiscoveryFailure) -> Unit,
    ): DirectDiscoverySession =
        Discovery(cleanup).also {
            advertisers.add(it)
            advertisedPorts.add(port)
            it.onStart = { peers.add(SocketChannel.open(InetSocketAddress("127.0.0.1", port))) }
            onAdvertise?.invoke(it)
        }

    override fun close() {
        peers.forEach(SocketChannel::close)
        server.close()
    }
}
