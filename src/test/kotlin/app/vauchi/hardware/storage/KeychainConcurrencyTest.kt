// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.vauchi.hardware.security.AndroidKeystoreDevice
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Feature: storage_key_upgrade.feature; a successful save must retain its wrapping alias.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class KeychainConcurrencyTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val legacy = LegacyKeyDevice()

    @Before fun install() = AndroidKeystoreDevice.install()

    @After fun uninstall() = AndroidKeystoreDevice.uninstall()

    @Test(timeout = 15000)
    fun anotherInstanceCannotDeleteTheWrappingAliasOfAStagedSave() {
        val original = AndroidKeychainStorage(context, legacy)
        original.saveKey("smk", ByteArray(32) { 7 })
        val staged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val deleteStarted = CountDownLatch(1)
        val deleteFinished = CountDownLatch(1)
        val files =
            NativeKeychainFiles(context, frameLimit(65536), commit = { source, destination ->
                staged.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
        val writer = AndroidKeychainStorage(files, AndroidStorageWrappingKey(true), legacy, 65536)
        val save = FutureTask { writer.saveKey("brk", ByteArray(32) { 9 }) }
        val saving = Thread(save, "keychain-save")
        val delete =
            FutureTask {
                deleteStarted.countDown()
                try {
                    original.deleteKey("smk")
                } finally {
                    deleteFinished.countDown()
                }
            }
        val deleting = Thread(delete, "keychain-delete")
        saving.start()
        try {
            assertTrue(staged.await(10, TimeUnit.SECONDS))
            deleting.start()
            assertTrue(deleteStarted.await(10, TimeUnit.SECONDS))
            val threads = JvmMonitorEvents()
            // Observe a scheduling event: deletion completes or contends on the staged writer's monitor.
            while (deleteFinished.count != 0L) {
                if (threads.contendsOn(deleting, saving)) break
                Thread.yield()
            }
        } finally {
            release.countDown()
            saving.join(10000)
            if (deleting.state != Thread.State.NEW) deleting.join(10000)
        }
        save.get(1, TimeUnit.SECONDS)
        delete.get(1, TimeUnit.SECONDS)
        assertArrayEquals(ByteArray(32) { 9 }, AndroidKeychainStorage(context, legacy).loadKey("brk"))
        assertEquals(null, original.loadKey("smk"))
        assertEquals(setOf("vauchi_keychain_key_v2"), AndroidKeystoreDevice.aliases())
    }
}

/** JMX is a host-JVM API, absent from Android's compile stubs. */
private class JvmMonitorEvents {
    private val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val threadInfo = Class.forName("java.lang.management.ThreadMXBean").getMethod("getThreadInfo", Long::class.javaPrimitiveType)
    private val info = Class.forName("java.lang.management.ThreadInfo")
    private val state = info.getMethod("getThreadState")
    private val ownerId = info.getMethod("getLockOwnerId")

    fun contendsOn(
        thread: Thread,
        owner: Thread,
    ): Boolean {
        val current = threadInfo.invoke(bean, thread.id) ?: return false
        return state.invoke(current) == Thread.State.BLOCKED && ownerId.invoke(current) == owner.id
    }
}
