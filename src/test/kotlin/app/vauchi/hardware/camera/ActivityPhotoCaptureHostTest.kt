// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow.extract
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_card_management.feature @avatar
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [PhotoActivityShadow::class])
class ActivityPhotoCaptureHostTest {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = owner.get()
    private val io = Executors.newSingleThreadExecutor()
    private val host = ActivityPhotoCaptureHost({ activity }, 4, io)
    private val results = mutableListOf<List<Byte>?>()
    private val failures = mutableListOf<Event>()
    private val proxies = mutableListOf<ActivityController<PhotoCaptureActivity>>()
    private val nativeCodes = mutableMapOf<PhotoCaptureActivity, Int>()

    @Before
    fun attachProviderToThisTestApplication() {
        val authority = "${activity.packageName}.vauchi.hardware.photos"
        val info = activity.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        val provider = PhotoFileProvider()
        // Robolectric replaces cache directories per test; attachInfo refreshes FileProvider's static path cache.
        provider.attachInfo(activity, info)
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun capture() = host.capture({ results += it?.toList() }, failures::add)

    private fun open(): Pair<PhotoCaptureActivity, Intent> {
        val launch = shadowOf(activity).nextStartedActivity
        assertEquals(PhotoCaptureActivity::class.java.name, launch.component!!.className)
        val proxy = Robolectric.buildActivity(PhotoCaptureActivity::class.java, launch).setup()
        proxies += proxy
        val native = shadowOf(proxy.get()).nextStartedActivityForResult
        nativeCodes[proxy.get()] = native.requestCode
        return proxy.get() to native.intent
    }

    private fun output(native: Intent): Uri = native.getParcelableExtra(MediaStore.EXTRA_OUTPUT)!!

    private fun write(
        native: Intent,
        bytes: ByteArray,
    ) {
        activity.contentResolver.openOutputStream(output(native))!!.use { it.write(bytes) }
    }

    private fun settleRead() {
        io.submit {}.get(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNoOutput() =
        assertEquals(
            emptyList<String>(),
            File(activity.cacheDir, "vauchi-camera").list()?.toList() ?: emptyList<String>(),
        )

    @After
    fun release() {
        host.close()
        io.shutdownNow()
        assertTrue(io.awaitTermination(10, TimeUnit.SECONDS))
        proxies.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        if (!activity.isDestroyed) owner.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun theCameraReceivesOnlyANarrowOwnedOutputGrant() {
        capture()
        val (proxy, native) = open()
        val uri = output(native)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, native.action)
        assertEquals("content", uri.scheme)
        assertEquals("${activity.packageName}.vauchi.hardware.photos", uri.authority)
        assertEquals(uri, native.clipData!!.getItemAt(0).uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, native.flags)
        val provider = activity.packageManager.resolveContentProvider(uri.authority!!, PackageManager.GET_META_DATA)!!
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        assertFalse(activity.packageManager.getActivityInfo(proxy.componentName, 0).exported)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<Event>(), failures)
    }

    @Test
    fun successReadsTheOwnedFileAndIgnoresReturnedData() {
        capture()
        val (proxy, native) = open()
        write(native, byteArrayOf(1, -1, 3, 4))
        shadowOf(proxy).receiveResult(native, Activity.RESULT_OK, Intent().setData(Uri.parse("content://untrusted/private")))
        settleRead()
        assertEquals(listOf(listOf<Byte>(1, -1, 3, 4)), results)
        assertEquals(emptyList<Event>(), failures)
        assertTrue(proxy.isFinishing)
        assertNoOutput()
    }

    @Test
    fun cameraCancellationCompletesOnceAndRemovesOutput() {
        capture()
        val (proxy, native) = open()
        write(native, byteArrayOf(1))
        shadowOf(proxy).receiveResult(native, Activity.RESULT_CANCELED, null)
        shadowOf(proxy).receiveResult(native, Activity.RESULT_CANCELED, null)
        assertEquals(listOf<List<Byte>?>(null), results)
        assertEquals(emptyList<Event>(), failures)
        assertTrue(proxy.isFinishing)
        assertNoOutput()
    }

    @Test
    fun closingALeaseDismissesTheCameraAndRejectsStaleResults() {
        val lease = capture()
        val (proxy, native) = open()
        lease.close()
        assertTrue(proxy.isFinishing)
        assertEquals(listOf(nativeCodes[proxy]), extract<PhotoActivityShadow>(proxy).dismissed)
        shadowOf(proxy).receiveResult(native, Activity.RESULT_OK, null)
        settleRead()
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<Event>(), failures)
        assertNoOutput()
        capture()
        val (replacement, next) = open()
        shadowOf(replacement).receiveResult(next, Activity.RESULT_CANCELED, null)
        assertEquals(listOf<List<Byte>?>(null), results)
    }

    @Test
    fun aCanceledCaptureCannotStartItsProxyLater() {
        capture().close()
        val launch = shadowOf(activity).nextStartedActivity
        val proxy = Robolectric.buildActivity(PhotoCaptureActivity::class.java, launch).setup()
        proxies += proxy
        assertTrue(proxy.get().isFinishing)
        assertEquals(null, shadowOf(proxy.get()).nextStartedActivity)
        assertEquals(emptyList<Event>(), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertNoOutput()
    }

    @Test
    fun emptyAndOversizedFilesAreFailuresRatherThanCancellation() {
        for ((bytes, error) in listOf(byteArrayOf() to "camera_photo_empty", byteArrayOf(1, 2, 3, 4, 5) to "camera_photo_too_large")) {
            capture()
            val (proxy, native) = open()
            write(native, bytes)
            shadowOf(proxy).receiveResult(native, Activity.RESULT_OK, null)
            settleRead()
            assertEquals(Event.HardwareError(error, "camera"), failures.last())
            assertEquals(emptyList<List<Byte>?>(), results)
            assertNoOutput()
        }
        assertEquals(2, failures.size)
    }

    @Test
    fun missingOutputReportsAFixedFailureWithoutThePrivatePath() {
        capture()
        val (proxy, native) = open()
        assertEquals(1, activity.contentResolver.delete(output(native), null, null))
        shadowOf(proxy).receiveResult(native, Activity.RESULT_OK, null)
        settleRead()
        assertEquals(listOf(Event.HardwareError("camera_photo_read_failed", "camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertNoOutput()
    }

    @Test
    fun destroyingTheOwnerEndsTheCameraWithOneFailure() {
        capture()
        val (proxy, native) = open()
        owner.pause().stop().destroy()
        shadowOf(proxy).receiveResult(native, Activity.RESULT_OK, null)
        settleRead()
        assertEquals(listOf(Event.HardwareUnavailable("camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertTrue(proxy.isFinishing)
        assertNoOutput()
    }

    @Test
    fun pausedAndClosedHostsCannotStartTheCamera() {
        owner.pause()
        capture()
        assertEquals(listOf(Event.HardwareUnavailable("camera")), failures)
        assertEquals(null, shadowOf(activity).nextStartedActivity)
        owner.resume()
        host.close()
        capture()
        assertEquals(List(2) { Event.HardwareUnavailable("camera") }, failures)
        assertEquals(null, shadowOf(activity).nextStartedActivity)
        assertNoOutput()
    }

    @Test
    fun overlappingCaptureIsRejectedWithoutCancelingTheOriginal() {
        capture()
        val (proxy, native) = open()
        capture()
        assertEquals(listOf(Event.HardwareUnavailable("camera")), failures)
        assertFalse(proxy.isFinishing)
        shadowOf(proxy).receiveResult(native, Activity.RESULT_CANCELED, null)
        assertEquals(listOf<List<Byte>?>(null), results)
        assertNoOutput()
    }
}

@Implements(Activity::class)
class PhotoActivityShadow : ShadowActivity() {
    val dismissed = mutableListOf<Int>()

    @Implementation
    fun finishActivity(requestCode: Int) {
        dismissed += requestCode
    }
}
