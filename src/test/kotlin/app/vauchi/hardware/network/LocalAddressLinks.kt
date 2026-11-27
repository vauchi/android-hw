// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.net.LinkAddress
import android.net.LinkProperties
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.net.InetAddress

// Android exposes address facts read-only; the fixture populates native objects (#773).
internal fun localAddressLinks(vararg addresses: String) =
    LinkProperties().also { links ->
        addresses.forEach { value ->
            val address =
                ReflectionHelpers.callConstructor(
                    LinkAddress::class.java,
                    ClassParameter.from(InetAddress::class.java, InetAddress.getByName(value.substringBefore('/'))),
                    ClassParameter.from(Int::class.javaPrimitiveType, value.substringAfter('/').toInt()),
                )
            ReflectionHelpers.callInstanceMethod<Boolean>(links, "addLinkAddress", ClassParameter.from(LinkAddress::class.java, address))
        }
    }
