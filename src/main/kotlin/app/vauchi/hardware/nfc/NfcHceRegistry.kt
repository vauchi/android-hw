// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import java.util.concurrent.atomic.AtomicReference

internal object NfcHceRegistry {
    private val active = AtomicReference<NfcHceChannel?>()

    fun open(
        onApdu: (ByteArray) -> Unit,
        onFailure: (NfcFailure) -> Unit,
    ): NfcHceChannel? {
        val channel = NfcHceChannel(onApdu, onFailure)
        if (active.compareAndSet(null, channel)) return channel
        channel.close()
        return null
    }

    fun receive(
        owner: Any,
        bytes: ByteArray,
        reply: (ByteArray) -> Unit,
    ): Boolean = active.get()?.receive(owner, bytes, reply) ?: false

    fun deactivate(owner: Any) {
        active.get()?.deactivate(owner)
    }

    fun release(channel: NfcHceChannel) {
        active.compareAndSet(channel, null)
    }
}

internal class NfcHceChannel(
    onApdu: (ByteArray) -> Unit,
    onFailure: (NfcFailure) -> Unit,
) : AutoCloseable {
    private val monitor = Any()
    private var callback: ((ByteArray) -> Unit)? = onApdu
    private var failed: ((NfcFailure) -> Unit)? = onFailure
    private var owner: Any? = null
    private var pending: ((ByteArray) -> Unit)? = null

    fun receive(
        source: Any,
        bytes: ByteArray,
        reply: (ByteArray) -> Unit,
    ): Boolean {
        val problem: NfcFailure?
        val deliver: ((ByteArray) -> Unit)?
        synchronized(monitor) {
            if (callback == null) return false
            problem =
                when {
                    bytes.size > 65544 -> NfcFailure.InvalidFrame
                    pending != null -> NfcFailure.Io
                    else -> null
                }
            deliver =
                if (problem == null) {
                    owner = source
                    pending = reply
                    callback
                } else {
                    null
                }
        }
        if (problem != null) {
            fail(problem)
        } else {
            try {
                deliver?.invoke(bytes.copyOf())
            } catch (_: Exception) {
                fail(NfcFailure.Io)
            }
        }
        return true
    }

    fun respond(apdus: List<ByteArray>) {
        if (apdus.size != 1 || apdus.single().isEmpty() || apdus.single().size > 65544) {
            fail(NfcFailure.InvalidFrame)
            return
        }
        var problem: NfcFailure? = null
        synchronized(monitor) {
            if (callback == null) return
            val reply = pending
            pending = null
            if (reply == null) {
                problem = NfcFailure.Io
            } else {
                try {
                    reply(apdus.single().copyOf())
                } catch (_: Exception) {
                    problem = NfcFailure.Io
                }
            }
        }
        problem?.let(::fail)
    }

    fun deactivate(source: Any) {
        if (synchronized(monitor) { owner === source }) fail(NfcFailure.Io)
    }

    private fun fail(problem: NfcFailure) {
        val deliver = synchronized(monitor) { failed.also { failed = null } }
        close()
        deliver?.invoke(problem)
    }

    override fun close() {
        synchronized(monitor) {
            callback = null
            failed = null
            pending = null
            owner = null
        }
        NfcHceRegistry.release(this)
    }
}
