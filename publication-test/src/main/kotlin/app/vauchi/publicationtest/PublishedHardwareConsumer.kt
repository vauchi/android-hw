// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.publicationtest

import android.content.Context
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import app.vauchi.contract.Command
import app.vauchi.hardware.AndroidHardwareExecutor

fun executePublishedCommand(
    executor: AndroidHardwareExecutor,
    command: Command,
): Boolean = executor.execute(command)

fun bindPublishedLifecycle(
    executor: AndroidHardwareExecutor,
    lifecycle: Lifecycle,
): Boolean = executor.bindToLifecycle(lifecycle)

fun publishedActivityContext(activity: FragmentActivity): Context = activity.applicationContext
