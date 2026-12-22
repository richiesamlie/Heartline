// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesScreenUrlTest {
    @Test
    fun acceptsOnlyValidHttpsUrls() {
        assertTrue(isSafeExternalUrl("https://github.com/richiesamlie/Heartline/releases"))
        assertTrue(isSafeExternalUrl("  HTTPS://objects.githubusercontent.com/app.apk "))
        assertFalse(isSafeExternalUrl("http://github.com/richiesamlie/Heartline"))
        assertFalse(isSafeExternalUrl("javascript:alert(1)"))
        assertFalse(isSafeExternalUrl("intent://scan/#Intent;scheme=heartline;end"))
        assertFalse(isSafeExternalUrl("file:///etc/passwd"))
        assertFalse(isSafeExternalUrl("heartline://phone/measure/ECG"))
        assertFalse(isSafeExternalUrl("https:///missing-host"))
        assertFalse(isSafeExternalUrl(""))
    }
}
