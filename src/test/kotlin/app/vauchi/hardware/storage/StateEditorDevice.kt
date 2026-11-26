// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSharedPreferences.ShadowSharedPreferencesEditorImpl

@Implements(className = "android.app.SharedPreferencesImpl\$EditorImpl", minSdk = 26, isInAndroidSdk = false)
class StateEditorDevice : ShadowSharedPreferencesEditorImpl() {
    companion object {
        var refuseCommit = false
    }

    @Implementation
    override fun commit(): Boolean = if (refuseCommit) false else super.commit()
}
