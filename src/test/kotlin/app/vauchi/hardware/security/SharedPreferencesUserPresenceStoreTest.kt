// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import app.vauchi.hardware.storage.StateEditorDevice
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [StateEditorDevice::class])
class SharedPreferencesUserPresenceStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val preferences = context.getSharedPreferences("vauchi_user_presence", Context.MODE_PRIVATE)
    private val store = SharedPreferencesUserPresenceStore(context)
    private val iv = ByteArray(12) { it.toByte() }
    private val ciphertext = ByteArray(48) { (it + 7).toByte() }
    private val wrapped = WrappedPresenceSecret(iv, ciphertext, UserPresenceBinding.Biometry)

    @After
    fun restoreNativeStorage() {
        StateEditorDevice.refuseCommit = false
    }

    @Test
    fun absentAndClearedSecretsDoNotAffectUnrelatedPreferences() {
        assertNull(store.load())
        preferences.edit().putString("other-native-setting", "kept").commit()
        store.save(wrapped)
        store.clear()
        assertNull(store.load())
        assertEquals("kept", preferences.getString("other-native-setting", null))
    }

    @Test
    fun aRecreatedStorePreservesBytesAndWireBindingsWithoutSharingMutableBuffers() {
        for (binding in listOf(UserPresenceBinding.Biometry, UserPresenceBinding.DeviceCredential, null)) {
            val sourceIv = iv.copyOf()
            val sourceCiphertext = ciphertext.copyOf()
            store.save(WrappedPresenceSecret(sourceIv, sourceCiphertext, binding))
            sourceIv.fill(99)
            sourceCiphertext.fill(99)
            val restored = SharedPreferencesUserPresenceStore(context).load()!!
            assertArrayEquals(iv, restored.iv)
            assertArrayEquals(ciphertext, restored.ciphertext)
            assertEquals(binding, restored.binding)
            assertEquals(binding?.wireValue, preferences.getString("binding", null))
        }
    }

    @Test
    fun existingAppPreferencesRemainReadableWithoutMigrationOrABinding() {
        preferences
            .edit()
            .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .commit()
        val restored = store.load()!!
        assertArrayEquals(iv, restored.iv)
        assertArrayEquals(ciphertext, restored.ciphertext)
        assertNull(restored.binding)
        assertEquals(2, preferences.all.size)
    }

    @Test
    fun anUnknownStoredBindingCannotBecomeALegacyEitherCheckBinding() {
        store.save(wrapped)
        for (binding in listOf("", "unknown", "BIOMETRY", "biometry\n")) {
            preferences.edit().putString("binding", binding).commit()
            assertNull(store.load())
            assertEquals(binding, preferences.getString("binding", null))
        }
    }

    @Test
    fun corruptedAndOversizedEncodedValuesAreRefusedWithoutRewritingStorage() {
        for ((field, value) in listOf(
            "iv" to "***",
            "iv" to "",
            "iv" to "A".repeat(17),
            "iv" to Base64.encodeToString(ByteArray(11), Base64.NO_WRAP),
            "ciphertext" to "A".repeat(65),
            "ciphertext" to Base64.encodeToString(ByteArray(47), Base64.NO_WRAP),
            "ciphertext" to "",
        )) {
            store.save(wrapped)
            preferences.edit().putString(field, value).commit()
            assertNull(store.load())
            assertEquals(value, preferences.getString(field, null))
        }
    }

    @Test
    fun invalidSealsAreRejectedBeforeReplacingAnExistingValue() {
        store.save(wrapped)
        for ((badIv, badCiphertext) in listOf(
            ByteArray(0) to ciphertext,
            ByteArray(11) to ciphertext,
            ByteArray(13) to ciphertext,
            iv to ByteArray(47),
            iv to ByteArray(49),
        )) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    store.save(WrappedPresenceSecret(badIv, badCiphertext, null))
                }
            assertEquals("invalid user-presence seal", error.message)
            assertArrayEquals(iv, store.load()!!.iv)
            assertArrayEquals(ciphertext, store.load()!!.ciphertext)
        }
    }

    @Test
    fun refusedCommitsAreReportedForBothSaveAndClearAndDoNotClaimSuccess() {
        store.save(wrapped)
        StateEditorDevice.refuseCommit = true
        val save = assertThrows(IllegalStateException::class.java) { store.save(wrapped) }
        val clear = assertThrows(IllegalStateException::class.java) { store.clear() }
        assertEquals("user-presence storage write failed", save.message)
        assertEquals("user-presence storage write failed", clear.message)
        StateEditorDevice.refuseCommit = false
        assertArrayEquals(ciphertext, store.load()!!.ciphertext)
    }

    @Test
    fun nativeAccessAndTypeFailuresBecomePayloadFreeHardwareOutcomes() =
        runBlocking {
            preferences
                .edit()
                .putInt("iv", 7)
                .putString("ciphertext", "opaque")
                .commit()
            val keys = SoftwarePresenceKeys()
            val prompt = PresencePromptDevice()
            val reveal = Command.RevealUserPresenceSecret("Core reason")
            assertEquals(Event.HardwareUnavailable("user_presence"), UserPresenceSecretPort(keys, prompt, store).execute(reveal))
            val denied =
                object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ): SharedPreferences = throw SecurityException("private native path")
                }
            val unavailable = SharedPreferencesUserPresenceStore(denied)
            assertEquals(Event.HardwareUnavailable("user_presence"), UserPresenceSecretPort(keys, prompt, unavailable).execute(reveal))
            assertEquals(emptyList<String>(), prompt.reasons)
            assertEquals(emptyList<UserPresenceBinding>(), keys.bindings)
        }
}
