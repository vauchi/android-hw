// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import java.nio.ByteBuffer
import java.util.UUID

internal object NativeBleValues {
    fun <T> bounded(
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

    fun attributeBytes(values: List<UByte>): ByteArray {
        require(values.size in 0..512) { "ble_attribute_value_too_large" }
        return bounded(values, 512).map(UByte::toByte).toByteArray()
    }

    fun fixedBytes(
        values: List<UByte>,
        size: Int,
    ): ByteArray {
        require(values.size == size) { "ble_uuid_invalid" }
        val owned = bounded(values, size)
        require(owned.size == size) { "ble_uuid_invalid" }
        return owned.map(UByte::toByte).toByteArray()
    }

    fun uuid(values: List<UByte>): UUID = ByteBuffer.wrap(fixedBytes(values, 16)).let { UUID(it.long, it.long) }
}
