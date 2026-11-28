// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattService
import android.bluetooth.le.AdvertiseSettings
import app.vauchi.contract.BleAdvertisedUuid
import app.vauchi.contract.BleAdvertisingMode
import app.vauchi.contract.BleAdvertisingTxPower
import app.vauchi.contract.BleGattPermissions
import app.vauchi.contract.BleGattProperties
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

// Feature: contact_exchange.feature @exchange — native execution of supplied BLE data.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class NativeBlePeripheralProfileTest {
    private val service = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f")
    private val characteristic = UUID.fromString("10111213-1415-1617-1819-1a1b1c1d1e1f")
    private val descriptor = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    @Test
    fun publishedPreparedProfileMapsToAndroidWithoutUsingTheLegacyFields() {
        val command = PreparedBleFixtures.peripheral().copy(serviceUuid = "unused legacy value", payload = listOf(99u))
        val profile = NativeBlePeripheralProfile.from(command)
        assertEquals(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY, profile.settings.mode)
        assertEquals(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM, profile.settings.txPowerLevel)
        assertEquals(0, profile.settings.timeout)
        assertTrue(profile.settings.isConnectable)
        assertFalse(profile.advertisement.includeDeviceName)
        assertEquals(
            listOf(service, UUID.fromString("0000aa55-0000-1000-8000-00805f9b34fb")),
            profile.advertisement.serviceUuids.map { it.uuid },
        )
        assertEquals(service, profile.service.uuid)
        assertEquals(BluetoothGattService.SERVICE_TYPE_PRIMARY, profile.service.type)
        val native = profile.service.getCharacteristic(characteristic)
        assertEquals(0x1a, native.properties)
        assertEquals(0x11, native.permissions)
        assertEquals(0x11, native.getDescriptor(descriptor).permissions)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), profile.initialCharacteristicValue(characteristic))
        assertArrayEquals(byteArrayOf(0, 0), profile.initialDescriptorValue(characteristic, descriptor))
    }

    @Test
    fun everySuppliedPropertyAndPermissionBitMapsIndependentlyOfItsUuid() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        for (bits in 0..127) {
            val original = prepared.service.characteristics.single()
            val changed =
                original.copy(
                    properties =
                        BleGattProperties(
                            indicate = bits and 16 != 0,
                            notify = bits and 8 != 0,
                            read = bits and 1 != 0,
                            write = bits and 4 != 0,
                            writeWithoutResponse = bits and 2 != 0,
                        ),
                    permissions = BleGattPermissions(read = bits and 32 != 0, write = bits and 64 != 0),
                )
            val profile =
                NativeBlePeripheralProfile.from(
                    command.copy(prepared = prepared.copy(service = prepared.service.copy(characteristics = listOf(changed)))),
                )
            val native = profile.service.getCharacteristic(characteristic)
            assertEquals((bits and 31) shl 1, native.properties)
            assertEquals((if (bits and 32 != 0) 1 else 0) or (if (bits and 64 != 0) 16 else 0), native.permissions)
        }
    }

    @Test
    fun radioParametersAndSecondaryServicesComeFromThePreparedData() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        for ((mode, nativeMode) in listOf(
            BleAdvertisingMode.LowPower to 0,
            BleAdvertisingMode.Balanced to 1,
            BleAdvertisingMode.LowLatency to 2,
        )) {
            for ((power, nativePower) in listOf(
                BleAdvertisingTxPower.UltraLow to 0,
                BleAdvertisingTxPower.Low to 1,
                BleAdvertisingTxPower.Medium to 2,
                BleAdvertisingTxPower.High to 3,
            )) {
                val parameters =
                    prepared.advertisement.parameters.copy(
                        mode = mode,
                        txPower = power,
                        timeoutMillis = 180000u,
                        connectable = false,
                        includeDeviceName = true,
                    )
                val profile =
                    NativeBlePeripheralProfile.from(
                        command.copy(
                            prepared =
                                prepared.copy(
                                    advertisement = prepared.advertisement.copy(parameters = parameters),
                                    service = prepared.service.copy(primary = false),
                                ),
                        ),
                    )
                assertEquals(nativeMode, profile.settings.mode)
                assertEquals(nativePower, profile.settings.txPowerLevel)
                assertEquals(180000, profile.settings.timeout)
                assertFalse(profile.settings.isConnectable)
                assertTrue(profile.advertisement.includeDeviceName)
                assertEquals(BluetoothGattService.SERVICE_TYPE_SECONDARY, profile.service.type)
            }
        }
    }

    @Test
    fun initialValuesAndReadinessPrefixesAreOwnedAndNeverReadBackFromMutableNativeValues() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val initial = mutableListOf<UByte>(7u, 8u)
        val prefix = mutableListOf<UByte>(1u)
        val changed =
            prepared.service.characteristics
                .single()
                .copy(initialValue = initial)
        val profile =
            NativeBlePeripheralProfile.from(
                command.copy(
                    prepared =
                        prepared.copy(
                            service = prepared.service.copy(characteristics = listOf(changed)),
                            readinessConditions = listOf(prepared.readinessConditions.single().copy(valuePrefix = prefix)),
                        ),
                ),
            )
        initial.clear()
        prefix[0] = 99u
        @Suppress("DEPRECATION")
        profile.service.getCharacteristic(characteristic).value = byteArrayOf(99)
        assertArrayEquals(byteArrayOf(7, 8), profile.initialCharacteristicValue(characteristic))
        val copy = profile.initialCharacteristicValue(characteristic)!!
        copy.fill(99)
        assertArrayEquals(byteArrayOf(7, 8), profile.initialCharacteristicValue(characteristic))
        val condition = profile.readiness.single()
        assertTrue(condition.matches(characteristic, descriptor, byteArrayOf(1, 0)))
        assertFalse(condition.matches(characteristic, descriptor, byteArrayOf(0, 1)))
        assertFalse(condition.matches(service, descriptor, byteArrayOf(1)))
        assertFalse(condition.matches(characteristic, service, byteArrayOf(1)))
        assertEquals(null, profile.initialCharacteristicValue(service))
    }

    @Test
    fun absentPreparationIsRejectedRatherThanReconstructedFromLegacyFields() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                NativeBlePeripheralProfile.from(PreparedBleFixtures.peripheral().copy(prepared = null))
            }
        assertEquals("ble_preparation_required", error.message)
    }

    @Test
    fun androidCannotSilentlyShortenAnExplicitlyWiderAdvertisementUuid() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val unrepresentable =
            listOf(
                BleAdvertisedUuid.Uuid32(listOf(0u, 0u, 0xaau, 0x55u)),
                BleAdvertisedUuid.Uuid128(
                    listOf(0u, 0u, 0xaau, 0x55u, 0u, 0u, 0x10u, 0u, 0x80u, 0u, 0u, 0x80u, 0x5fu, 0x9bu, 0x34u, 0xfbu),
                ),
            )
        for (uuid in unrepresentable) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBlePeripheralProfile.from(
                        command.copy(prepared = prepared.copy(advertisement = prepared.advertisement.copy(serviceUuids = listOf(uuid)))),
                    )
                }
            assertEquals("ble_advertised_uuid_width_unrepresentable", error.message)
        }
        val wide = BleAdvertisedUuid.Uuid32(listOf(1u, 2u, 3u, 4u))
        val profile =
            NativeBlePeripheralProfile.from(
                command.copy(prepared = prepared.copy(advertisement = prepared.advertisement.copy(serviceUuids = listOf(wide)))),
            )
        assertEquals(
            UUID.fromString("01020304-0000-1000-8000-00805f9b34fb"),
            profile.advertisement.serviceUuids
                .single()
                .uuid,
        )
    }

    @Test
    fun timeoutBeyondTheAndroidLimitIsRejectedBeforeUIntConversion() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        for (timeout in listOf(180001u, UInt.MAX_VALUE)) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBlePeripheralProfile.from(
                        command.copy(
                            prepared =
                                prepared.copy(
                                    advertisement =
                                        prepared.advertisement.copy(
                                            parameters = prepared.advertisement.parameters.copy(timeoutMillis = timeout),
                                        ),
                                ),
                        ),
                    )
                }
            assertEquals("ble_advertising_timeout_unrepresentable", error.message)
        }
    }

    @Test
    fun oversizedConstructedValuesAreRejectedBeforeTheirContentsAreRead() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val oversized =
            object : AbstractList<UByte>() {
                override val size: Int = Int.MAX_VALUE

                override fun get(index: Int): UByte = error("oversized bytes must not be read")
            }
        val changed =
            prepared.service.characteristics
                .single()
                .copy(initialValue = oversized)
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                NativeBlePeripheralProfile.from(
                    command.copy(prepared = prepared.copy(service = prepared.service.copy(characteristics = listOf(changed)))),
                )
            }
        assertEquals("ble_attribute_value_too_large", error.message)
    }

    @Test
    fun changingCollectionSizesCannotChooseAnUncheckedAllocationCapacity() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val elements = prepared.service.characteristics
        val changing =
            object : AbstractList<app.vauchi.contract.BleGattCharacteristicSpec>() {
                private var sizeRead = false
                override val size: Int
                    get() {
                        check(!sizeRead) { "unchecked allocation size would now be Int.MAX_VALUE" }
                        sizeRead = true
                        return 1
                    }

                override fun get(index: Int) = elements[index]

                override fun iterator() = elements.iterator()
            }
        val profile =
            NativeBlePeripheralProfile.from(
                command.copy(prepared = prepared.copy(service = prepared.service.copy(characteristics = changing))),
            )
        assertEquals(
            characteristic,
            profile.service.characteristics
                .single()
                .uuid,
        )
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), profile.initialCharacteristicValue(characteristic))
    }

    @Test
    fun allConstructedCollectionsKeepThePublishedSchemaCeilings() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val original = prepared.service.characteristics.single()
        val cases =
            listOf(
                prepared.copy(
                    advertisement = prepared.advertisement.copy(serviceUuids = List(33) { prepared.advertisement.serviceUuids.first() }),
                ),
                prepared.copy(service = prepared.service.copy(characteristics = List(17) { original })),
                prepared.copy(
                    service =
                        prepared.service.copy(
                            characteristics =
                                listOf(
                                    original.copy(
                                        descriptors =
                                            List(5) {
                                                original.descriptors.single()
                                            },
                                    ),
                                ),
                        ),
                ),
                prepared.copy(readinessConditions = List(17) { prepared.readinessConditions.single() }),
            )
        for (value in cases) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBlePeripheralProfile.from(command.copy(prepared = value))
                }
            assertEquals("ble_profile_collection_too_large", error.message)
        }
    }

    @Test
    fun byteValuesAccept512AndReject513AcrossAttributesDescriptorsAndConditions() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val original = prepared.service.characteristics.single()
        for (size in listOf(512, 513)) {
            val bytes = List(size) { 0xabu.toUByte() }
            val changed = original.copy(descriptors = listOf(original.descriptors.single().copy(value = bytes)))
            val values =
                listOf(
                    prepared.copy(service = prepared.service.copy(characteristics = listOf(original.copy(initialValue = bytes)))),
                    prepared.copy(service = prepared.service.copy(characteristics = listOf(changed))),
                    prepared.copy(readinessConditions = listOf(prepared.readinessConditions.single().copy(valuePrefix = bytes))),
                )
            for ((index, value) in values.withIndex()) {
                if (size == 513) {
                    val error =
                        assertThrows(IllegalArgumentException::class.java) {
                            NativeBlePeripheralProfile.from(command.copy(prepared = value))
                        }
                    assertEquals("ble_attribute_value_too_large", error.message)
                } else {
                    val profile = NativeBlePeripheralProfile.from(command.copy(prepared = value))
                    when (index) {
                        0 -> {
                            assertArrayEquals(ByteArray(512) { 0xab.toByte() }, profile.initialCharacteristicValue(characteristic))
                        }

                        1 -> {
                            assertArrayEquals(ByteArray(512) { 0xab.toByte() }, profile.initialDescriptorValue(characteristic, descriptor))
                        }

                        else -> {
                            assertTrue(profile.readiness.single().matches(characteristic, descriptor, ByteArray(512) { 0xab.toByte() }))
                            assertFalse(profile.readiness.single().matches(characteristic, descriptor, ByteArray(511) { 0xab.toByte() }))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun invalidUuidsDuplicateAttributesAndMissingReadinessTargetsAreRejected() {
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val original = prepared.service.characteristics.single()
        val cases =
            listOf(
                prepared.copy(service = prepared.service.copy(uuid = List(15) { 0u.toUByte() })) to "ble_uuid_invalid",
                prepared.copy(service = prepared.service.copy(characteristics = listOf(original, original))) to
                    "ble_duplicate_characteristic",
                prepared.copy(
                    service =
                        prepared.service.copy(
                            characteristics =
                                listOf(
                                    original.copy(
                                        descriptors =
                                            List(2) {
                                                original.descriptors.single()
                                            },
                                    ),
                                ),
                        ),
                ) to
                    "ble_duplicate_descriptor",
                prepared.copy(
                    readinessConditions = listOf(prepared.readinessConditions.single().copy(characteristicUuid = prepared.service.uuid)),
                ) to
                    "ble_readiness_attribute_missing",
            )
        for ((value, message) in cases) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBlePeripheralProfile.from(command.copy(prepared = value))
                }
            assertEquals(message, error.message)
        }
    }
}
