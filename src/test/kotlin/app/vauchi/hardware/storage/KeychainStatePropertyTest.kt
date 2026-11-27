// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.vauchi.hardware.security.AndroidKeystoreDevice
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Feature: storage_key_upgrade.feature; opaque byte storage through restart/delete programs.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class KeychainStatePropertyTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val legacy = LegacyKeyDevice()
    private val names = listOf("smk", "storage_bootstrap", "brk", "native-é-😀", "a.b-c_2")

    private fun backend() = AndroidKeychainStorage(context, legacy, maximumKeyBytes = 64)

    @Before fun install() = AndroidKeystoreDevice.install()

    @After fun uninstall() = AndroidKeystoreDevice.uninstall()

    @Test
    fun arbitraryByteProgramsMatchStorageAndAliasLifetimeAcrossRecreation(): Unit =
        runBlocking {
            checkAll(40, Arb.list(Arb.int(0..3), 1..35), Arb.list(Arb.byte(), 0..64)) { program, raw ->
                var store = backend()
                names.forEach(store::deleteKey)
                val expected = mutableMapOf<String, ByteArray>()
                for ((index, action) in program.withIndex()) {
                    val name = names[index % names.size]
                    when (action) {
                        0 -> {
                            val input = raw.toByteArray()
                            expected[name] = input.copyOf()
                            store.saveKey(name, input)
                            input.fill(0)
                        }

                        1 -> {
                            assertArrayEquals(expected[name], store.loadKey(name))
                        }

                        2 -> {
                            store.deleteKey(name)
                            expected.remove(name)
                        }

                        3 -> {
                            store = backend()
                        }
                    }
                    for (key in names) assertArrayEquals(expected[key], store.loadKey(key))
                    assertEquals(
                        if (expected.isEmpty()) emptySet<String>() else setOf("vauchi_keychain_key_v2"),
                        AndroidKeystoreDevice.aliases(),
                    )
                }
            }
        }
}
