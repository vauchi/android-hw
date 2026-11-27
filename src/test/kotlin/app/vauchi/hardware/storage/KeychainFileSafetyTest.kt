// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import android.security.keystore.UserNotAuthenticatedException
import androidx.test.core.app.ApplicationProvider
import app.vauchi.hardware.security.AndroidKeystoreDevice
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

// Feature: storage_key_upgrade.feature; ASVS DC-01/DC-03/DC-05.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class KeychainFileSafetyTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val legacy = LegacyKeyDevice()
    private val keys = AndroidStorageWrappingKey(true)

    private fun file(name: String) = File(context.filesDir, "keychain/$name")

    private fun storage(
        files: KeychainFiles = NativeKeychainFiles(context, frameLimit(64)),
        maximum: Int = 64,
    ) = AndroidKeychainStorage(files, keys, legacy, maximum)

    @Before fun install() = AndroidKeystoreDevice.install()

    @After fun uninstall() = AndroidKeystoreDevice.uninstall()

    @Test
    fun hostileNamesCannotReachFilesOrCreateAnAlias() {
        val store = storage()
        for (name in listOf("", ".", "..", "../smk", "/smk", "a/b", "a\\b", "a\u0000", "a\n", "\uD800", "x".repeat(256), "é".repeat(128))) {
            assertThrows(KeychainFailure.OperationFailed::class.java) { store.saveKey(name, byteArrayOf(1)) }
            assertThrows(KeychainFailure.OperationFailed::class.java) { store.loadKey(name) }
            assertThrows(KeychainFailure.OperationFailed::class.java) { store.deleteKey(name) }
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }
        assertFalse(File(context.filesDir, "smk").exists())
    }

    @Test
    fun aSymlinkCannotExposeOrOverwriteAnotherFile() {
        val outside = File(context.cacheDir, "outside").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        file("smk").parentFile!!.mkdirs()
        Files.createSymbolicLink(file("smk").toPath(), outside.toPath())
        val store = storage()
        assertThrows(KeychainFailure.OperationFailed::class.java) { store.loadKey("smk") }
        assertThrows(KeychainFailure.OperationFailed::class.java) { store.saveKey("smk", byteArrayOf(1)) }
        assertThrows(KeychainFailure.OperationFailed::class.java) { store.deleteKey("smk") }
        assertArrayEquals(byteArrayOf(9, 8, 7), outside.readBytes())
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun aSymlinkedKeyDirectoryCannotRedirectStorage() {
        val outside = File(context.cacheDir, "outside-directory").apply { mkdirs() }
        Files.createSymbolicLink(file("smk").parentFile!!.toPath(), outside.toPath())
        assertThrows(KeychainFailure.OperationFailed::class.java) { storage().saveKey("smk", byteArrayOf(1)) }
        assertEquals(emptyList<String>(), outside.list()!!.toList())
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun failedAtomicReplacementPreservesTheOldKeyAndRemovesStagingOutput() {
        val normal = storage()
        normal.saveKey("smk", ByteArray(32) { 7 })
        val before = file("smk").readBytes()
        val failing = NativeKeychainFiles(context, frameLimit(64), commit = { _, _ -> throw IOException("private file path") })
        val error = assertThrows(KeychainFailure.OperationFailed::class.java) { storage(failing).saveKey("smk", ByteArray(32) { 9 }) }
        assertEquals("Native keychain operation failed", error.message)
        assertEquals(null, error.cause)
        assertArrayEquals(before, file("smk").readBytes())
        assertArrayEquals(ByteArray(32) { 7 }, normal.loadKey("smk"))
        assertEquals(emptyList<String>(), context.cacheDir.list()!!.filter { it.startsWith("vauchi-keychain-") })
    }

    @Test
    fun rawAndEncryptedBudgetsRejectOversizeBeforeReplacingExistingData() {
        val store = AndroidKeychainStorage(context, legacy, maximumKeyBytes = 4)
        store.saveKey("smk", byteArrayOf(1, 2, 3, 4))
        val before = file("smk").readBytes()
        assertThrows(KeychainFailure.OperationFailed::class.java) { store.saveKey("smk", byteArrayOf(1, 2, 3, 4, 5)) }
        assertArrayEquals(before, file("smk").readBytes())
        file("smk").writeBytes(ByteArray(33))
        assertThrows(KeychainFailure.OperationFailed::class.java) { store.loadKey("smk") }
        assertEquals(setOf(MASTER), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun aFileThatGrowsAfterPreflightIsRejectedAndItsStreamCloses() {
        val normal = AndroidKeychainStorage(context, legacy, maximumKeyBytes = 4)
        normal.saveKey("smk", byteArrayOf(1, 2, 3, 4))
        var closed = false
        val growing =
            NativeKeychainFiles(context, frameLimit(4), openInput = {
                object : ByteArrayInputStream(ByteArray(34)) {
                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        if (length == 0) throw AssertionError("Bounded key reads must make progress")
                        return super.read(buffer, offset, length)
                    }

                    override fun close() {
                        closed = true
                    }
                }
            })
        assertThrows(KeychainFailure.OperationFailed::class.java) { storage(growing, 4).loadKey("smk") }
        assertTrue(closed)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), normal.loadKey("smk"))
    }

    @Test
    fun nativeAuthenticationFailureLeavesDataIntactAndDoesNotPreventDeletion() {
        storage().saveKey("smk", ByteArray(32) { 7 })
        val before = file("smk").readBytes()
        val locked =
            object : StorageWrappingKey by keys {
                override fun forRead(): javax.crypto.SecretKey = throw UserNotAuthenticatedException("private native state")

                override fun forWrite(): javax.crypto.SecretKey = throw UserNotAuthenticatedException("private native state")
            }
        val store = AndroidKeychainStorage(NativeKeychainFiles(context, frameLimit(64)), locked, legacy, 64)
        assertThrows(KeychainFailure.AuthenticationRequired::class.java) { store.loadKey("smk") }
        assertThrows(KeychainFailure.AuthenticationRequired::class.java) { store.saveKey("smk", ByteArray(32) { 9 }) }
        assertArrayEquals(before, file("smk").readBytes())
        store.deleteKey("smk")
        assertFalse(file("smk").exists())
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun wipeFailureStillUnlinksAndAttemptsLegacyAndWrappingKeyCleanup() {
        legacy.value = ByteArray(32) { 7 }
        storage().saveKey("storage_bootstrap", ByteArray(32) { 9 })
        val failing = NativeKeychainFiles(context, frameLimit(64), openWipe = { throw IOException("private wipe details") })
        val error = assertThrows(KeychainFailure.OperationFailed::class.java) { storage(failing).deleteKey("storage_bootstrap") }
        assertEquals("Native keychain operation failed", error.message)
        assertEquals(null, error.cause)
        assertFalse(file("storage_bootstrap").exists())
        assertEquals(null, legacy.value)
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun oversizedCorruptFilesAreUnlinkedWithoutAnUnboundedWipe() {
        storage().saveKey("smk", ByteArray(32) { 7 })
        file("smk").writeBytes(ByteArray(1024))
        var opened = false
        val bounded =
            NativeKeychainFiles(context, frameLimit(64), openWipe = {
                opened = true
                throw IOException("must not open")
            })
        storage(bounded).deleteKey("smk")
        assertFalse(opened)
        assertFalse(file("smk").exists())
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun directoryEnumerationFailureCannotEraseAnUnprovenEmptyStore() {
        val files = NativeKeychainFiles(context, frameLimit(64))
        storage(files).saveKey("smk", ByteArray(32) { 7 })
        val inaccessible =
            object : KeychainFiles by files {
                override fun isEmpty(): Boolean = throw IOException("private directory")
            }
        assertThrows(KeychainFailure.OperationFailed::class.java) { storage(inaccessible).deleteKey("smk") }
        assertFalse(file("smk").exists())
        assertEquals(setOf(MASTER), AndroidKeystoreDevice.aliases())
    }

    private companion object {
        const val MASTER = "vauchi_keychain_key_v2"
    }
}
