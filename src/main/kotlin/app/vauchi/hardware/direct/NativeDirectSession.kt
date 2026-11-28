// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Handler
import android.os.Looper
import app.vauchi.contract.DirectFrame
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class NativeDirectSession(
    request: NativeDirectRequest,
    private val tools: DirectNativeTools,
    private val callbacks: DirectCallbacks,
    cleanup: DirectCleanupSignal,
) : DirectSession,
    DirectWorkerTask {
    private enum class Stage { New, Browsing, Preparing, Queued, Connecting, Io, Terminal }

    private class Outcome(
        val bytes: ByteArray? = null,
        val failure: DirectFailure? = null,
    )

    private val guard = Any()
    private val main = Handler(Looper.getMainLooper())
    private val cleanupFailed = AtomicBoolean()
    private var request: NativeDirectRequest? = request
    private var stage = Stage.New
    private var cancelled = false
    private var browser: DirectDiscoverySession? = null
    private var advertiser: DirectDiscoverySession? = null
    private var browseTimer: AutoCloseable? = null
    private var connectionTimer: AutoCloseable? = null
    private var work: AutoCloseable? = null
    private var connection: DirectTcpConnection? = null
    private var endpoint: DirectNsdEndpoint? = null
    private var deadline: DirectIoDeadline? = null
    private var connectionToken: Any? = null
    private var pending: Outcome? = null
    private val signal =
        run {
            val flag = cleanupFailed
            val parent = cleanup
            val handler = main
            val owner = WeakReference(this)
            DirectCleanupSignal {
                if (flag.compareAndSet(false, true)) {
                    parent.failed()
                    handler.post { owner.get()?.finish(Outcome(failure = DirectFailure.Cleanup)) }
                }
            }
        }
    private val retirements = DirectNativeRetirements(signal)

    override fun start(): Boolean {
        val req =
            synchronized(guard) {
                if (stage != Stage.New) return false
                requireNotNull(request).also {
                    stage =
                        if (it.isInitiator &&
                            it.browseTimeoutMillis > 0
                        ) {
                            Stage.Browsing
                        } else {
                            Stage.Preparing
                        }
                }
            }
        try {
            if (req.isInitiator && req.browseTimeoutMillis > 0) startBrowse(req) else beginWork(null)
        } catch (error: Exception) {
            finish(Outcome(failure = classify(error)))
        }
        return true
    }

    private fun startBrowse(req: NativeDirectRequest) {
        val owner = WeakReference(this)
        val candidate =
            tools.browse(
                req,
                signal,
                object : DirectDiscoveryCallbacks {
                    override fun resolved(endpoint: DirectNsdEndpoint) {
                        owner.get()?.selected(endpoint)
                    }

                    override fun failure(reason: DirectDiscoveryFailure) {
                        val session = owner.get() ?: return
                        when (reason) {
                            DirectDiscoveryFailure.Cleanup -> session.finish(Outcome(failure = DirectFailure.Cleanup))
                            DirectDiscoveryFailure.Capacity -> session.finish(Outcome(failure = DirectFailure.Capacity))
                            else -> session.selected(null)
                        }
                    }
                },
            )
        if (!adopt(candidate, { stage == Stage.Browsing }) { browser = candidate }) return
        val timer = tools.schedule(req.browseTimeoutMillis) { owner.get()?.selected(null) }
        if (!adopt(timer, { stage == Stage.Browsing }) { browseTimer = timer }) return
        if (!candidate.start()) selected(null)
    }

    private fun selected(observed: DirectNsdEndpoint?) {
        val old =
            synchronized(guard) {
                if (stage != Stage.Browsing) return
                stage = Stage.Preparing
                val old =
                    listOfNotNull(browser, browseTimer).also {
                        browser = null
                        browseTimer = null
                    }
                retirements.retire(old)
            }
        if (!release(old)) {
            finish(Outcome(failure = DirectFailure.Cleanup))
            return
        }
        try {
            beginWork(observed)
        } catch (error: Exception) {
            finish(Outcome(failure = classify(error)))
        }
    }

    private fun beginWork(observed: DirectNsdEndpoint?) {
        val req = synchronized(guard) { if (stage == Stage.Preparing) request else null } ?: return
        if (cleanupFailed.get()) {
            finish(Outcome(failure = DirectFailure.Cleanup))
            return
        }
        if (req.ioTimeoutMillis == 0L) {
            finish(Outcome(failure = DirectFailure.Timeout))
            return
        }
        val candidate = tools.connection()
        val token = Any()
        if (!adopt(candidate, { stage == Stage.Preparing }) {
                connection = candidate
                endpoint = observed
                deadline = DirectIoDeadline(req.ioTimeoutMillis, tools::nanoTime)
                connectionToken = token
                stage = Stage.Queued
            }
        ) {
            return
        }
        val owner = WeakReference(this)
        val timer = tools.schedule(req.ioTimeoutMillis) { owner.get()?.connectionExpired(token) }
        if (!adopt(
                timer,
                { connectionToken === token && stage in listOf(Stage.Queued, Stage.Connecting) },
            ) { connectionTimer = timer }
        ) {
            return
        }
        if (synchronized(guard) { stage != Stage.Queued }) return
        val job = tools.submit(WeakReference<DirectWorkerTask>(this))
        if (job == null) {
            finish(Outcome(failure = DirectFailure.Capacity))
        } else {
            adopt(job, { stage != Stage.Terminal }) { work = job }
        }
    }

    private fun connectionExpired(token: Any) {
        finish(Outcome(failure = DirectFailure.Timeout), eligible = {
            connectionToken === token && stage in listOf(Stage.Queued, Stage.Connecting)
        })
    }

    override fun run() {
        val req =
            synchronized(guard) {
                if (stage != Stage.Queued) return
                stage = Stage.Connecting
                requireNotNull(request)
            }
        try {
            val socket = synchronized(guard) { requireNotNull(connection) }
            val io =
                if (req.isInitiator) {
                    remaining()
                    val destination = synchronized(guard) { endpoint } ?: tools.resolve(req.fallbackHost, req.port)
                    socket.connect(destination.socketAddress, remaining(), req.ioTimeoutMillis, destination::bind)
                } else {
                    remaining()
                    val port = socket.listen(req.port)
                    remaining()
                    startAdvertiser(req, port)
                    socket.accept(remaining(), req.ioTimeoutMillis)
                }
            remaining()
            val timer =
                synchronized(guard) {
                    checkActive()
                    stage = Stage.Io
                    connectionToken = null
                    retirements.retire(listOfNotNull(connectionTimer)).also { connectionTimer = null }
                }
            if (!release(timer)) throw DirectSessionCleanupException()
            val bytes = DirectFrame.exchange(io.input, io.output, req.payload(), req.isInitiator)
            finish(Outcome(bytes = bytes), cancelWork = false)
        } catch (error: Exception) {
            finish(Outcome(failure = classify(error)), cancelWork = false)
        }
    }

    private fun startAdvertiser(
        req: NativeDirectRequest,
        port: Int,
    ) {
        val owner = WeakReference(this)
        val candidate =
            tools.advertise(req, port, signal) { reason ->
                if (reason == DirectDiscoveryFailure.Cleanup) owner.get()?.finish(Outcome(failure = DirectFailure.Cleanup))
            }
        if (!adopt(candidate, { stage == Stage.Connecting }) { advertiser = candidate }) return
        try {
            candidate.start()
        } catch (error: DirectDiscoveryCleanupException) {
            throw error
        } catch (_: Exception) {
            // Ordinary advertisement failure leaves the supplied manual TCP listener usable.
        }
    }

    private fun checkActive() {
        if (cleanupFailed.get()) throw DirectSessionCleanupException()
        if (stage == Stage.Terminal) throw IOException("direct_cancelled")
    }

    private fun remaining(): Long =
        synchronized(guard) {
            checkActive()
            val nanos = requireNotNull(deadline).remainingNanos()
            nanos / 1000000L + if (nanos % 1000000L == 0L) 0 else 1
        }

    private fun adopt(
        resource: AutoCloseable,
        eligible: () -> Boolean,
        take: () -> Unit,
    ): Boolean {
        var rejected: DirectNativeRetirements.Retirement? = null
        val accepted =
            synchronized(guard) {
                if (!eligible() || cleanupFailed.get()) {
                    rejected = retirements.retire(listOf(resource))
                    false
                } else {
                    take()
                    true
                }
            }
        if (!accepted) release(rejected)
        return accepted
    }

    private fun classify(error: Exception): DirectFailure =
        when (error) {
            is DirectSessionCleanupException, is DirectDiscoveryCleanupException, is DirectTcpCleanupException -> DirectFailure.Cleanup
            is SocketTimeoutException -> DirectFailure.Timeout
            is SecurityException -> DirectFailure.Denied
            else -> DirectFailure.Io
        }

    private fun detach(cancelWork: Boolean): DirectNativeRetirements.Retirement? {
        val resources = listOfNotNull(connection, if (cancelWork) work else null, browseTimer, connectionTimer, browser, advertiser)
        browser = null
        advertiser = null
        browseTimer = null
        connectionTimer = null
        connection = null
        work = null
        endpoint = null
        deadline = null
        connectionToken = null
        request = null
        return retirements.retire(resources)
    }

    private fun release(retirement: DirectNativeRetirements.Retirement?): Boolean = retirements.release(retirement) && !cleanupFailed.get()

    private fun finish(
        outcome: Outcome,
        cancelWork: Boolean = true,
        eligible: () -> Boolean = { true },
    ) {
        if (outcome.failure == DirectFailure.Cleanup) signal.failed()
        val resources =
            synchronized(guard) {
                if (!eligible()) return
                if (stage == Stage.Terminal) {
                    if (cleanupFailed.get() && pending != null) pending = Outcome(failure = DirectFailure.Cleanup)
                    return
                }
                stage = Stage.Terminal
                detach(cancelWork)
            }
        val clean = release(resources)
        synchronized(guard) {
            if (cancelled) return
            pending = if (clean) outcome else Outcome(failure = DirectFailure.Cleanup)
        }
        val owner = WeakReference(this)
        if (!main.post { owner.get()?.deliver() }) {
            close()
            callbacks.failed(DirectFailure.Io)
        }
    }

    private fun deliver() {
        val result =
            synchronized(guard) {
                if (cancelled) return
                pending.also { pending = null }
            } ?: return
        try {
            val reason = if (cleanupFailed.get()) DirectFailure.Cleanup else result.failure
            if (reason != null) callbacks.failed(reason) else callbacks.received(requireNotNull(result.bytes))
        } catch (_: Exception) {
            close()
        }
    }

    override fun close() {
        val resources =
            synchronized(guard) {
                cancelled = true
                pending = null
                stage = Stage.Terminal
                detach(cancelWork = true)
            }
        release(resources)
        retirements.await()
        if (cleanupFailed.get()) throw DirectSessionCleanupException()
    }
}
