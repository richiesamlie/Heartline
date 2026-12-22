// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.help

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HelpStatusTest {
    @Test
    fun lateRepliesDoNotReplaceAnotherRequestOrDowngradeDelivery() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        store.receive("end|abc|Submitting")
        store.receive("end|abc|Delivered|5")
        store.receive("end|xyz|Failed|4")
        store.receive("end|abc|Submitted|2")
        assertEquals("Delivered", store.resultCode("abc"))
        assertEquals("Failed", store.resultCode("xyz"))
    }
}
