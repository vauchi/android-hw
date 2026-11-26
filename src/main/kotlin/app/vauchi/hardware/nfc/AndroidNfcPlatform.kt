// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class AndroidNfcPlatform(
    context: Context,
    private val host: NfcReaderHost?,
    private val main: Executor,
    private val io: Executor,
    private val isoDep: (Tag) -> IsoDep? = IsoDep::get,
) : NfcPlatform {
    private val application = context.applicationContext

    fun isAvailable(): Boolean =
        try {
            NfcAdapter.getDefaultAdapter(application)?.isEnabled == true
        } catch (_: Exception) {
            false
        }

    override fun session(
        onApdu: (ByteArray) -> Unit,
        onFailure: (NfcFailure) -> Unit,
    ): NfcSession = NativeSession(onApdu, onFailure)

    private inner class NativeSession(
        private val onApdu: (ByteArray) -> Unit,
        private val onFailure: (NfcFailure) -> Unit,
    ) : NfcSession {
        private val closed = AtomicBoolean(false)
        private val started = AtomicBoolean(false)
        private val readerLease = AtomicReference<AutoCloseable?>()
        private val connection = AtomicReference<IsoDep?>()
        private val channel = AtomicReference<NfcHceChannel?>()
        private var reader = false

        override fun start(apdus: List<ByteArray>) {
            check(started.compareAndSet(false, true)) { "NFC session already started" }
            reader = apdus.isNotEmpty()
            main.execute {
                if (closed.get()) return@execute
                guarded {
                    if (NfcAdapter.getDefaultAdapter(application)?.isEnabled != true) {
                        fail(NfcFailure.Unavailable)
                    } else if (reader) {
                        val lease = host?.open({ tag -> discovered(tag, apdus) }, { fail(NfcFailure.Unavailable) })
                        if (lease == null) fail(NfcFailure.Unavailable) else retain(readerLease, lease)
                    } else {
                        val lease = NfcHceRegistry.open({ bytes -> if (!closed.get()) onApdu(bytes) }, ::fail)
                        if (lease == null) fail(NfcFailure.Unavailable) else retain(channel, lease)
                    }
                }
            }
        }

        private fun <T : AutoCloseable> retain(
            slot: AtomicReference<T?>,
            lease: T,
        ) {
            slot.set(lease)
            if (closed.get()) slot.getAndSet(null)?.close()
        }

        private fun discovered(
            tag: Tag,
            apdus: List<ByteArray>,
        ) {
            submitTag {
                if (closed.get() || connection.get() != null) return@submitTag
                guarded {
                    val device = isoDep(tag)
                    if (device == null) {
                        fail(NfcFailure.Unavailable)
                        return@guarded
                    }
                    if (!connection.compareAndSet(null, device)) return@guarded
                    if (closed.get()) {
                        connection.compareAndSet(device, null)
                        device.close()
                        return@guarded
                    }
                    device.connect()
                    // A cancelled connect may still acquire the OS resource after close returned.
                    if (closed.get() || connection.get() !== device) {
                        device.close()
                        return@guarded
                    }
                    device.timeout = 5000
                    transceive(device, apdus)
                }
            }
        }

        private fun submitTag(operation: Runnable) {
            if (closed.get()) return
            try {
                io.execute(operation)
            } catch (_: RejectedExecutionException) {
                fail(NfcFailure.Io)
            }
        }

        override fun send(apdus: List<ByteArray>) {
            if (reader) {
                io.execute {
                    if (closed.get()) return@execute
                    guarded {
                        val device = connection.get()
                        if (device == null) fail(NfcFailure.Unavailable) else transceive(device, apdus)
                    }
                }
            } else {
                main.execute {
                    if (closed.get()) return@execute
                    guarded {
                        val lease = channel.get()
                        if (lease == null) fail(NfcFailure.Unavailable) else lease.respond(apdus)
                    }
                }
            }
        }

        private fun transceive(
            device: IsoDep,
            apdus: List<ByteArray>,
        ) {
            for (frame in apdus) {
                if (closed.get() || connection.get() !== device) return
                val response = device.transceive(frame)
                if (!closed.get() && connection.get() === device) onApdu(response)
            }
        }

        private inline fun guarded(operation: () -> Unit) {
            try {
                operation()
            } catch (_: SecurityException) {
                fail(NfcFailure.Denied)
            } catch (_: Exception) {
                fail(NfcFailure.Io)
            }
        }

        private fun fail(problem: NfcFailure) {
            if (!closed.get()) onFailure(problem)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var failed = false
            try {
                connection.getAndSet(null)?.close()
            } catch (_: Exception) {
                failed = true
            }
            try {
                channel.getAndSet(null)?.close()
            } catch (_: Exception) {
                failed = true
            }
            val lease = readerLease.getAndSet(null)
            main.execute {
                try {
                    lease?.close()
                } catch (_: Exception) {
                    onFailure(NfcFailure.Cleanup)
                }
            }
            if (failed) throw IllegalStateException("Native NFC cleanup failed")
        }
    }
}
