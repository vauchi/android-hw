// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/** Acquire and close reader leases on the main thread. */
fun interface NfcReaderHost {
    fun open(
        onTag: (Tag) -> Unit,
        onUnavailable: () -> Unit,
    ): AutoCloseable
}

class ActivityNfcReaderHost(
    private val activity: Activity,
    private val lifecycle: Lifecycle,
) : NfcReaderHost {
    private var active: ReaderLease? = null

    override fun open(
        onTag: (Tag) -> Unit,
        onUnavailable: () -> Unit,
    ): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper()) { "NFC host requires main thread" }
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        if (active != null || adapter?.isEnabled != true ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || activity.isFinishing || activity.isDestroyed
        ) {
            onUnavailable()
            return AutoCloseable {}
        }
        val lease = ReaderLease(adapter, onTag, onUnavailable)
        active = lease
        try {
            lifecycle.addObserver(lease)
            adapter.enableReaderMode(
                activity,
                lease::discovered,
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                null,
            )
        } catch (error: Exception) {
            try {
                lease.close()
            } catch (_: Exception) {
            }
            throw error
        }
        return lease
    }

    private inner class ReaderLease(
        private val adapter: NfcAdapter,
        private var onTag: ((Tag) -> Unit)?,
        private var onUnavailable: (() -> Unit)?,
    ) : AutoCloseable,
        LifecycleEventObserver {
        private val closed = AtomicBoolean(false)

        fun discovered(tag: Tag) {
            if (!closed.get()) onTag?.invoke(tag)
        }

        override fun onStateChanged(
            source: LifecycleOwner,
            event: Lifecycle.Event,
        ) {
            if (event != Lifecycle.Event.ON_PAUSE && event != Lifecycle.Event.ON_DESTROY) return
            if (closed.get()) return
            val unavailable = onUnavailable
            try {
                close()
            } catch (_: Exception) {
            }
            unavailable?.invoke()
        }

        override fun close() {
            check(Looper.myLooper() == Looper.getMainLooper()) { "NFC host requires main thread" }
            if (!closed.compareAndSet(false, true)) return
            onTag = null
            onUnavailable = null
            if (active === this) active = null
            try {
                lifecycle.removeObserver(this)
            } finally {
                adapter.disableReaderMode(activity)
            }
        }
    }
}
