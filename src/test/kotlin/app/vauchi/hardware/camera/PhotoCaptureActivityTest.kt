// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File

// Feature: contact_card_management.feature @avatar
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [PhotoLaunchActivityShadow::class])
class PhotoCaptureActivityTest {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = owner.get()
    private val host = ActivityPhotoCaptureHost({ activity }, 1024)
    private val results = mutableListOf<List<Byte>?>()
    private val failures = mutableListOf<Event>()
    private val proxies = mutableListOf<ActivityController<PhotoCaptureActivity>>()

    @Before
    fun attachProvider() {
        val authority = "${activity.packageName}.vauchi.hardware.photos"
        val info = activity.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        val provider = PhotoFileProvider()
        provider.attachInfo(activity, info)
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun launch(failure: RuntimeException? = null): ActivityController<PhotoCaptureActivity> {
        host.capture({ results += it?.toList() }, failures::add)
        val controller = Robolectric.buildActivity(PhotoCaptureActivity::class.java, shadowOf(activity).nextStartedActivity)
        Shadow.extract<PhotoLaunchActivityShadow>(controller.get()).failure = failure
        proxies += controller
        return controller.setup()
    }

    @After
    fun release() {
        host.close()
        proxies.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        if (!activity.isDestroyed) owner.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun nativeLaunchFailuresAreCameraScopedWithoutExceptionDetails() {
        val cases =
            listOf(
                SecurityException("private native state") to Event.PermissionDenied("camera"),
                ActivityNotFoundException("private resolution details") to Event.HardwareUnavailable("camera"),
                IllegalStateException("private exception details") to Event.HardwareError("camera_photo_start_failed", "camera"),
            )
        for ((failure, expected) in cases) {
            val proxy = launch(failure).get()
            assertEquals(expected, failures.last())
            assertTrue(proxy.isFinishing)
            assertEquals(emptyList<List<Byte>?>(), results)
            assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
        }
        assertEquals(cases.map { it.second }, failures)
    }

    @Test
    fun proxyRecreationDoesNotLaunchAnotherCameraAndStillReceivesTheResult() {
        val controller = launch()
        val native = shadowOf(controller.get()).nextStartedActivityForResult
        assertEquals(native.intent, shadowOf(controller.get()).nextStartedActivity)
        val previous = controller.get()
        controller.recreate()
        val replacement = controller.get()
        assertTrue(previous.isDestroyed)
        assertFalse(replacement.isFinishing)
        assertEquals(null, shadowOf(replacement).nextStartedActivity)
        ReflectionHelpers.callInstanceMethod<Unit>(
            replacement,
            "onActivityResult",
            ClassParameter.from(Int::class.javaPrimitiveType, native.requestCode),
            ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_CANCELED),
            ClassParameter.from(Intent::class.java, null),
        )
        assertEquals(listOf<List<Byte>?>(null), results)
        assertEquals(emptyList<Event>(), failures)
        assertTrue(replacement.isFinishing)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }

    @Test
    fun losingTheProxyWithoutAConfigurationChangeReleasesItsOutput() {
        val controller = launch()
        controller.pause().stop().destroy()
        assertEquals(listOf(Event.HardwareUnavailable("camera")), failures)
        assertEquals(emptyList<List<Byte>?>(), results)
        assertEquals(emptyList<String>(), File(activity.cacheDir, "vauchi-camera").list()!!.toList())
    }
}

@Implements(Activity::class)
class PhotoLaunchActivityShadow : ShadowActivity() {
    var failure: RuntimeException? = null

    @Implementation
    fun startActivityForResult(
        intent: Intent,
        requestCode: Int,
    ) {
        failure?.let { throw it }
        Shadow.directlyOn<Unit, Activity>(
            realActivity,
            Activity::class.java,
            "startActivityForResult",
            ClassParameter.from(Intent::class.java, intent),
            ClassParameter.from(Int::class.javaPrimitiveType, requestCode),
        )
    }
}
