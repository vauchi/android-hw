// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNfcAdapter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class ActivityNfcReaderHostTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private val controller =
        run {
            val application = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
            ShadowNfcAdapter.setNfcHardwareExists(true)
            Robolectric.buildActivity(Activity::class.java).setup()
        }
    private val activity = controller.get()
    private val owner = Owner().also { it.lifecycle.currentState = Lifecycle.State.RESUMED }
    private val adapter = requireNotNull(NfcAdapter.getDefaultAdapter(activity))
    private val shadow = shadowOf(adapter).also { it.setEnabled(true) }
    private val host = ActivityNfcReaderHost(activity, owner.lifecycle)
    private val leases = mutableListOf<AutoCloseable>()
    private val tags = mutableListOf<Tag>()
    private var unavailable = 0

    private fun open(): AutoCloseable = host.open(tags::add) { unavailable++ }.also(leases::add)

    @After
    fun destroyActivity() {
        leases.forEach { it.close() }
        controller.pause().stop().destroy()
    }

    @Test
    fun theReaderLeaseForwardsTagsAndDisablesOnHostPause() {
        open()
        assertTrue(shadow.isInReaderMode)
        val tag = ShadowNfcAdapter.createMockTag()
        shadow.dispatchTagDiscovered(tag)
        assertEquals(listOf(tag), tags)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertFalse(shadow.isInReaderMode)
        assertEquals(1, unavailable)
        assertEquals(0, owner.lifecycle.observerCount)
    }

    @Test
    fun staleLeaseCloseCannotDisableAReplacementReader() {
        val old = open()
        old.close()
        open()
        old.close()
        assertTrue(shadow.isInReaderMode)
        shadow.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
        assertEquals(1, tags.size)
        assertEquals(0, unavailable)
    }

    @Test
    fun disabledHardwareAndAnInactiveHostDoNotStartPolling() {
        shadow.setEnabled(false)
        open()
        assertFalse(shadow.isInReaderMode)
        assertEquals(1, unavailable)
        shadow.setEnabled(true)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        open()
        assertFalse(shadow.isInReaderMode)
        assertEquals(2, unavailable)
    }

    @Test
    fun aSecondOpenCannotStealTheActiveHostsTagCallback() {
        open()
        val stolen = mutableListOf<Tag>()
        host.open(stolen::add) { unavailable++ }.also(leases::add)
        shadow.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
        assertEquals(1, unavailable)
        assertTrue(stolen.isEmpty())
        assertEquals(1, tags.size)
    }
}
