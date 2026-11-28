// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattCharacteristic
import app.vauchi.contract.BleWriteMode
import app.vauchi.contract.Command
import app.vauchi.hardware.ble.NativeBleValues.attributeBytes
import app.vauchi.hardware.ble.NativeBleValues.bounded
import app.vauchi.hardware.ble.NativeBleValues.uuid
import java.util.UUID

internal class NativeBleSubscription(
    val characteristic: UUID,
    val descriptor: UUID,
    private val bytes: ByteArray,
) {
    fun value(): ByteArray = bytes.copyOf()
}

internal class NativeBleRetry(
    val incompleteDiscoveryDelaysMillis: List<Long>,
    val missingAttributeDelaysMillis: List<Long>,
    val busyOrTimeoutDelaysMillis: List<Long>,
    val operationTimeoutMillis: Long,
)

internal class NativeBleCentralProfile private constructor(
    val service: UUID,
    val requestedMtu: Int,
    val requiredCharacteristics: List<UUID>,
    val subscriptions: List<NativeBleSubscription>,
    val writeModes: Map<UUID, Int>,
    val retry: NativeBleRetry,
) {
    companion object {
        fun from(command: Command.BleConnect): NativeBleCentralProfile {
            val source = requireNotNull(command.prepared) { "ble_preparation_required" }
            require(source.requestedMtu.toInt() in 23..517) { "ble_mtu_unrepresentable" }
            val required = bounded(source.requiredCharacteristics, 16).map(::uuid)
            require(required.distinct().size == required.size) { "ble_duplicate_attribute" }
            val subscriptions =
                bounded(source.subscriptions, 16).map {
                    NativeBleSubscription(uuid(it.characteristicUuid), uuid(it.descriptorUuid), attributeBytes(it.value))
                }
            require(
                subscriptions.map { it.characteristic to it.descriptor }.distinct().size == subscriptions.size,
            ) { "ble_duplicate_attribute" }
            val writes =
                bounded(source.writeModes, 16).map {
                    uuid(it.characteristicUuid) to
                        when (it.mode) {
                            BleWriteMode.WithResponse -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            BleWriteMode.WithoutResponse -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        }
                }
            require(writes.map { it.first }.distinct().size == writes.size) { "ble_duplicate_attribute" }
            val retry = source.retry
            return NativeBleCentralProfile(
                uuid(source.serviceUuid),
                source.requestedMtu.toInt(),
                required,
                subscriptions,
                writes.toMap(),
                NativeBleRetry(
                    bounded(retry.incompleteDiscoveryDelaysMillis, 32).map(UInt::toLong),
                    bounded(retry.missingAttributeDelaysMillis, 32).map(UInt::toLong),
                    bounded(retry.busyOrTimeoutDelaysMillis, 32).map(UInt::toLong),
                    retry.operationTimeoutMillis.toLong(),
                ),
            )
        }
    }
}
