// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_card_management.feature @avatar; ASVS DC-01/DC-03/DC-05.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class PhotoCaptureReadTest {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = owner.get()
    private val io = Executors.newSingleThreadExecutor()
    private val results = mutableListOf<List<Byte>?>()
    private val failures = mutableListOf<Event>()
    private var host: ActivityPhotoCaptureHost? = null
    private var proxy: PhotoCaptureActivity? = null

    @Before
    fun attachProvider() {
        val authority = "${activity.packageName}.vauchi.hardware.photos"
        val info = activity.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        val provider = PhotoFileProvider()
        provider.attachInfo(activity, info)
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun capture(open: (File) -> InputStream): AutoCloseable {
        val next = ActivityPhotoCaptureHost({ activity }, 4, io, openInput = open)
        host = next
        val lease = next.capture({ results += it?.toList() }, failures::add)
        val launch = shadowOf(activity).nextStartedActivity
        val camera = Robolectric.buildActivity(PhotoCaptureActivity::class.java, launch).setup().get()
        proxy = camera
        val native = shadowOf(camera).nextStartedActivityForResult.intent
        val uri = native.getParcelableExtra<android.net.Uri>(MediaStore.EXTRA_OUTPUT)!!
        activity.contentResolver.openOutputStream(uri)!!.use { it.write(byteArrayOf(1)) }
        shadowOf(camera).receiveResult(native, Activity.RESULT_OK, Intent())
        return lease
    }

    private fun settle() {
        io.submit {}.get(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun release() {
        host?.close()
        io.shutdownNow()
        assertTrue(io.awaitTermination(10, TimeUnit.SECONDS))
        if (!activity.isDestroyed) owner.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun bytesThatGrowPastThePreflightLengthCannotExceedTheReadBudget() {
        var closed = false
        var mainRead = false
        capture {
            object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    mainRead = Looper.myLooper() == Looper.getMainLooper()
                    return super.read(buffer, offset, length)
                }

                override fun close() {
                    closed = true
                }
            }
        }
        settle()
        assertFalse(mainRead)
        assertTrue(closed)
        assertEquals(listOf(Event.HardwareError("camera_photo_too_large", "camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }

    @Test
    fun cancellationClosesAnActiveReadAndCannotDeliverItsBytes() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val lease =
            capture {
                object : ByteArrayInputStream(byteArrayOf(1, 2)) {
                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        entered.countDown()
                        assertTrue(released.await(10, TimeUnit.SECONDS))
                        return super.read(buffer, offset, length)
                    }

                    override fun close() {
                        closed.countDown()
                        released.countDown()
                    }
                }
            }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            lease.close()
            assertEquals(0L, closed.count)
        } finally {
            released.countDown()
        }
        settle()
        assertTrue(proxy!!.isFinishing)
        assertEquals(emptyList<Event>(), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }

    @Test
    fun nativeReadExceptionsNeverExposeTheirMessages() {
        capture { throw IOException("private-photo-path-and-provider-details") }
        settle()
        assertEquals(listOf(Event.HardwareError("camera_photo_read_failed", "camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }

    @Test
    fun aRejectedReadReleasesItsOutputAndReportsAFixedFailure() {
        io.shutdown()
        var opened = false
        capture {
            opened = true
            ByteArrayInputStream(byteArrayOf(1))
        }
        assertFalse(opened)
        assertEquals(listOf(Event.HardwareError("camera_photo_read_failed", "camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertTrue(proxy!!.isFinishing)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }
}
