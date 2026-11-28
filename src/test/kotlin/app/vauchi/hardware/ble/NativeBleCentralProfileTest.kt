// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattCharacteristic
import app.vauchi.contract.BleWriteMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

// Feature: contact_exchange.feature @exchange — execute Core's central preparation.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class NativeBleCentralProfileTest {
    private val command = PreparedBleFixtures.central()
    private val prepared = requireNotNull(command.prepared)
    private val characteristic = UUID.fromString("10111213-1415-1617-1819-1a1b1c1d1e1f")

    @Test
    fun publishedFixtureSuppliesTheEntireNativeCentralProfile() {
        val profile = NativeBleCentralProfile.from(command.copy(deviceId = "identity is not profile policy"))
        assertEquals(UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f"), profile.service)
        assertEquals(247, profile.requestedMtu)
        assertEquals(listOf(characteristic), profile.requiredCharacteristics)
        val subscription = profile.subscriptions.single()
        assertEquals(characteristic, subscription.characteristic)
        assertEquals(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), subscription.descriptor)
        assertArrayEquals(byteArrayOf(1, 0), subscription.value())
        assertEquals(mapOf(characteristic to BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT), profile.writeModes)
        assertEquals(listOf(50L, 100L), profile.retry.incompleteDiscoveryDelaysMillis)
        assertEquals(listOf(25L, 50L), profile.retry.missingAttributeDelaysMillis)
        assertEquals(listOf(10L, 20L), profile.retry.busyOrTimeoutDelaysMillis)
        assertEquals(250L, profile.retry.operationTimeoutMillis)
    }

    @Test
    fun providedWriteModesMtuAndRetrySequencesAreUsedWithoutLegacyDefaults() {
        val source =
            prepared.copy(
                requestedMtu = 517u,
                writeModes = listOf(prepared.writeModes.single().copy(mode = BleWriteMode.WithoutResponse)),
                retry =
                    prepared.retry.copy(
                        incompleteDiscoveryDelaysMillis = emptyList(),
                        missingAttributeDelaysMillis = listOf(7u),
                        busyOrTimeoutDelaysMillis = listOf(11u, 13u, 17u),
                        operationTimeoutMillis = 29u,
                    ),
            )
        val profile = NativeBleCentralProfile.from(command.copy(prepared = source))
        assertEquals(517, profile.requestedMtu)
        assertEquals(mapOf(characteristic to BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE), profile.writeModes)
        assertEquals(emptyList<Long>(), profile.retry.incompleteDiscoveryDelaysMillis)
        assertEquals(listOf(7L), profile.retry.missingAttributeDelaysMillis)
        assertEquals(listOf(11L, 13L, 17L), profile.retry.busyOrTimeoutDelaysMillis)
        assertEquals(29L, profile.retry.operationTimeoutMillis)
    }

    @Test
    fun unsignedTimerValuesRemainLongAndZeroIsNotReplacedWithAHiddenDeadline() {
        val profile =
            NativeBleCentralProfile.from(
                command.copy(
                    prepared =
                        prepared.copy(
                            retry =
                                prepared.retry.copy(
                                    busyOrTimeoutDelaysMillis = listOf(0u, UInt.MAX_VALUE),
                                    operationTimeoutMillis = UInt.MAX_VALUE,
                                ),
                        ),
                ),
            )
        assertEquals(listOf(0L, 4294967295L), profile.retry.busyOrTimeoutDelaysMillis)
        assertEquals(4294967295L, profile.retry.operationTimeoutMillis)
        val zero =
            NativeBleCentralProfile.from(
                command.copy(prepared = prepared.copy(retry = prepared.retry.copy(operationTimeoutMillis = 0u))),
            )
        assertEquals(0L, zero.retry.operationTimeoutMillis)
    }

    @Test
    fun subscriptionBytesAreOwnedAndEveryNativeReadReturnsACopy() {
        val input = mutableListOf<UByte>(4u, 5u)
        val profile =
            NativeBleCentralProfile.from(
                command.copy(
                    prepared =
                        prepared.copy(
                            subscriptions = listOf(prepared.subscriptions.single().copy(value = input)),
                        ),
                ),
            )
        input.fill(99u)
        val subscription = profile.subscriptions.single()
        val first = subscription.value()
        assertArrayEquals(byteArrayOf(4, 5), first)
        first.fill(88)
        assertArrayEquals(byteArrayOf(4, 5), subscription.value())
    }

    @Test
    fun missingPreparationAndUnrepresentableMtuAreRejected() {
        assertEquals(
            "ble_preparation_required",
            assertThrows(IllegalArgumentException::class.java) {
                NativeBleCentralProfile.from(command.copy(prepared = null))
            }.message,
        )
        for (mtu in listOf(0, 22, 518, 65535)) {
            assertEquals(
                "ble_mtu_unrepresentable",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBleCentralProfile.from(command.copy(prepared = prepared.copy(requestedMtu = mtu.toUShort())))
                }.message,
            )
        }
    }

    @Test
    fun everyUuidFieldRequiresExactlySixteenBytes() {
        for (bytes in listOf(List<UByte>(15) { 0u }, List<UByte>(17) { 0u })) {
            val changed =
                listOf(
                    prepared.copy(serviceUuid = bytes),
                    prepared.copy(requiredCharacteristics = listOf(bytes)),
                    prepared.copy(writeModes = listOf(prepared.writeModes.single().copy(characteristicUuid = bytes))),
                    prepared.copy(subscriptions = listOf(prepared.subscriptions.single().copy(characteristicUuid = bytes))),
                    prepared.copy(subscriptions = listOf(prepared.subscriptions.single().copy(descriptorUuid = bytes))),
                )
            for (source in changed) {
                assertEquals(
                    "ble_uuid_invalid",
                    assertThrows(IllegalArgumentException::class.java) {
                        NativeBleCentralProfile.from(command.copy(prepared = source))
                    }.message,
                )
            }
        }
    }

    @Test
    fun constructedDtosCannotBypassAnyCollectionBound() {
        val changed =
            listOf(
                prepared.copy(requiredCharacteristics = List(17) { prepared.requiredCharacteristics.single() }),
                prepared.copy(subscriptions = List(17) { prepared.subscriptions.single() }),
                prepared.copy(writeModes = List(17) { prepared.writeModes.single() }),
                prepared.copy(retry = prepared.retry.copy(incompleteDiscoveryDelaysMillis = List(33) { 0u })),
                prepared.copy(retry = prepared.retry.copy(missingAttributeDelaysMillis = List(33) { 0u })),
                prepared.copy(retry = prepared.retry.copy(busyOrTimeoutDelaysMillis = List(33) { 0u })),
            )
        for (source in changed) {
            assertEquals(
                "ble_profile_collection_too_large",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBleCentralProfile.from(command.copy(prepared = source))
                }.message,
            )
        }
    }

    @Test
    fun duplicateRequiredAttributesWriteModesAndSubscriptionsAreRejected() {
        val changed =
            listOf(
                prepared.copy(requiredCharacteristics = prepared.requiredCharacteristics + prepared.requiredCharacteristics),
                prepared.copy(writeModes = prepared.writeModes + prepared.writeModes),
                prepared.copy(subscriptions = prepared.subscriptions + prepared.subscriptions),
            )
        for (source in changed) {
            assertEquals(
                "ble_duplicate_attribute",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBleCentralProfile.from(command.copy(prepared = source))
                }.message,
            )
        }
    }

    @Test
    fun attributeBytesAcceptTheExactNativeLimitAndRejectOneMore() {
        val maximum = List<UByte>(512) { 17u }
        val profile =
            NativeBleCentralProfile.from(
                command.copy(
                    prepared =
                        prepared.copy(
                            subscriptions = listOf(prepared.subscriptions.single().copy(value = maximum)),
                        ),
                ),
            )
        assertArrayEquals(ByteArray(512) { 17 }, profile.subscriptions.single().value())
        assertEquals(
            "ble_attribute_value_too_large",
            assertThrows(IllegalArgumentException::class.java) {
                NativeBleCentralProfile.from(
                    command.copy(
                        prepared =
                            prepared.copy(
                                subscriptions = listOf(prepared.subscriptions.single().copy(value = maximum + 18u)),
                            ),
                    ),
                )
            }.message,
        )
    }
}
