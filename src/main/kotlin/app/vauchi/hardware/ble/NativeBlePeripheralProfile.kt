// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import app.vauchi.contract.BleAdvertisedUuid
import app.vauchi.contract.BleAdvertisingMode
import app.vauchi.contract.BleAdvertisingTxPower
import app.vauchi.contract.BleGattPermissions
import app.vauchi.contract.BleGattProperties
import app.vauchi.contract.Command
import java.nio.ByteBuffer
import java.util.UUID

internal class NativeBleReadiness(
    val characteristic: UUID,
    val descriptor: UUID,
    private val prefix: ByteArray,
) {
    fun matches(
        characteristic: UUID,
        descriptor: UUID,
        value: ByteArray,
    ): Boolean =
        this.characteristic == characteristic && this.descriptor == descriptor &&
            value.size >= prefix.size && prefix.indices.all { value[it] == prefix[it] }
}

internal class NativeBlePeripheralProfile private constructor(
    val settings: AdvertiseSettings,
    val advertisement: AdvertiseData,
    val service: BluetoothGattService,
    val readiness: List<NativeBleReadiness>,
    private val characteristicValues: Map<UUID, ByteArray>,
    private val descriptorValues: Map<Pair<UUID, UUID>, ByteArray>,
) {
    fun initialCharacteristicValue(uuid: UUID): ByteArray? = characteristicValues[uuid]?.copyOf()

    fun initialDescriptorValue(
        characteristic: UUID,
        descriptor: UUID,
    ): ByteArray? = descriptorValues[characteristic to descriptor]?.copyOf()

    companion object {
        private val bluetoothBase = UUID.fromString("00000000-0000-1000-8000-00805f9b34fb")

        fun from(command: Command.BleStartAdvertising): NativeBlePeripheralProfile {
            val prepared = requireNotNull(command.prepared) { "ble_preparation_required" }
            val parameters = prepared.advertisement.parameters
            require(parameters.timeoutMillis <= 180000u) { "ble_advertising_timeout_unrepresentable" }
            val settings =
                AdvertiseSettings
                    .Builder()
                    .setAdvertiseMode(
                        when (parameters.mode) {
                            BleAdvertisingMode.LowPower -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
                            BleAdvertisingMode.Balanced -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
                            BleAdvertisingMode.LowLatency -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                        },
                    ).setTxPowerLevel(
                        when (parameters.txPower) {
                            BleAdvertisingTxPower.UltraLow -> AdvertiseSettings.ADVERTISE_TX_POWER_ULTRA_LOW
                            BleAdvertisingTxPower.Low -> AdvertiseSettings.ADVERTISE_TX_POWER_LOW
                            BleAdvertisingTxPower.Medium -> AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
                            BleAdvertisingTxPower.High -> AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
                        },
                    ).setConnectable(parameters.connectable)
                    .setTimeout(parameters.timeoutMillis.toInt())
                    .build()
            val advertising = AdvertiseData.Builder().setIncludeDeviceName(parameters.includeDeviceName)
            for (uuid in bounded(prepared.advertisement.serviceUuids, 32)) {
                advertising.addServiceUuid(ParcelUuid(advertisedUuid(uuid)))
            }
            val service =
                BluetoothGattService(
                    uuid(prepared.service.uuid),
                    if (prepared.service.primary) BluetoothGattService.SERVICE_TYPE_PRIMARY else BluetoothGattService.SERVICE_TYPE_SECONDARY,
                )
            val characteristicValues = mutableMapOf<UUID, ByteArray>()
            val descriptorValues = mutableMapOf<Pair<UUID, UUID>, ByteArray>()
            for (characteristic in bounded(prepared.service.characteristics, 16)) {
                val id = uuid(characteristic.uuid)
                require(!characteristicValues.containsKey(id)) { "ble_duplicate_characteristic" }
                characteristicValues[id] = attributeBytes(characteristic.initialValue)
                val native = BluetoothGattCharacteristic(id, properties(characteristic.properties), permissions(characteristic.permissions))
                for (descriptor in bounded(characteristic.descriptors, 4)) {
                    val descriptorId = uuid(descriptor.uuid)
                    val key = id to descriptorId
                    require(!descriptorValues.containsKey(key)) { "ble_duplicate_descriptor" }
                    descriptorValues[key] = attributeBytes(descriptor.value)
                    require(
                        native.addDescriptor(BluetoothGattDescriptor(descriptorId, permissions(descriptor.permissions))),
                    ) { "ble_descriptor_invalid" }
                }
                require(service.addCharacteristic(native)) { "ble_characteristic_invalid" }
            }
            val readiness =
                bounded(prepared.readinessConditions, 16).map {
                    val characteristic = uuid(it.characteristicUuid)
                    val descriptor = uuid(it.descriptorUuid)
                    require(descriptorValues.containsKey(characteristic to descriptor)) { "ble_readiness_attribute_missing" }
                    NativeBleReadiness(characteristic, descriptor, attributeBytes(it.valuePrefix))
                }
            return NativeBlePeripheralProfile(settings, advertising.build(), service, readiness, characteristicValues, descriptorValues)
        }

        private fun <T> bounded(
            values: List<T>,
            maximum: Int,
        ): List<T> {
            val size = values.size
            require(size in 0..maximum) { "ble_profile_collection_too_large" }
            val owned = ArrayList<T>(size)
            for (value in values) {
                require(owned.size < maximum) { "ble_profile_collection_too_large" }
                owned.add(value)
            }
            return owned
        }

        private fun attributeBytes(values: List<UByte>): ByteArray {
            require(values.size in 0..512) { "ble_attribute_value_too_large" }
            return bounded(values, 512).map(UByte::toByte).toByteArray()
        }

        private fun fixedBytes(
            values: List<UByte>,
            size: Int,
        ): ByteArray {
            require(values.size == size) { "ble_uuid_invalid" }
            val owned = bounded(values, size)
            require(owned.size == size) { "ble_uuid_invalid" }
            return owned.map(UByte::toByte).toByteArray()
        }

        private fun uuid(values: List<UByte>): UUID = ByteBuffer.wrap(fixedBytes(values, 16)).let { UUID(it.long, it.long) }

        private fun advertisedUuid(value: BleAdvertisedUuid): UUID =
            when (value) {
                is BleAdvertisedUuid.Uuid16 -> {
                    shortUuid(fixedBytes(value.value, 2))
                }

                is BleAdvertisedUuid.Uuid32 -> {
                    val bytes = fixedBytes(value.value, 4)
                    require(bytes[0] != 0.toByte() || bytes[1] != 0.toByte()) { "ble_advertised_uuid_width_unrepresentable" }
                    shortUuid(bytes)
                }

                is BleAdvertisedUuid.Uuid128 -> {
                    val uuid = uuid(value.value)
                    // Android BluetoothUuid.uuidToBytes chooses the shortest representation.
                    // Refuse requests whose explicit width AdvertiseData cannot preserve.
                    require(
                        uuid.leastSignificantBits != bluetoothBase.leastSignificantBits ||
                            (uuid.mostSignificantBits and 0xffffffffL) != bluetoothBase.mostSignificantBits,
                    ) {
                        "ble_advertised_uuid_width_unrepresentable"
                    }
                    uuid
                }
            }

        private fun shortUuid(bytes: ByteArray): UUID {
            var identifier = 0L
            for (byte in bytes) identifier = (identifier shl 8) or (byte.toLong() and 0xff)
            return UUID((identifier shl 32) or bluetoothBase.mostSignificantBits, bluetoothBase.leastSignificantBits)
        }

        private fun permissions(value: BleGattPermissions): Int =
            (if (value.read) BluetoothGattCharacteristic.PERMISSION_READ else 0) or
                (if (value.write) BluetoothGattCharacteristic.PERMISSION_WRITE else 0)

        private fun properties(value: BleGattProperties): Int =
            (if (value.read) BluetoothGattCharacteristic.PROPERTY_READ else 0) or
                (if (value.write) BluetoothGattCharacteristic.PROPERTY_WRITE else 0) or
                (if (value.writeWithoutResponse) BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE else 0) or
                (if (value.notify) BluetoothGattCharacteristic.PROPERTY_NOTIFY else 0) or
                (if (value.indicate) BluetoothGattCharacteristic.PROPERTY_INDICATE else 0)
    }
}
