// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.help

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun staleAndPracticeNoticesCannotReplaceAnActiveRequest() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        val due = System.currentTimeMillis() + 50_000L
        store.receive("start|active|$due|SOS")
        val savedDue = store.activeDueMs()
        store.receive("start|old|${due - 10_000L}|HIGH")
        store.receive("start|practice-1|${due + 2_000L}|PRACTICE")
        store.receive("end|old|Cancelled")
        assertEquals("active", store.currentId())
        assertEquals(savedDue, store.activeDueMs())
        store.receive("end|active|Cancelled")
        assertEquals(0L, store.activeDueMs())
    }

    @Test
    fun startClampsSmallClockSkewAndRejectsExcessiveSkew() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        val now = System.currentTimeMillis()

        store.receive("start|real-1|${now + 65_000L}|HIGH")
        assertEquals("real-1", store.currentId())
        assertTrue(store.activeDueMs() <= System.currentTimeMillis() + 60_500L)

        store.receive("start|too-far|${now + 75_000L}|HIGH")
        assertEquals("real-1", store.currentId())
    }

    @Test
    fun practiceDoesNotOverrideActiveRealCountdown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        val now = System.currentTimeMillis()

        store.receive("start|real-2|${now + 45_000L}|SOS")
        store.receive("start|practice-1|${now + 30_000L}|PRACTICE")
        assertEquals("real-2", store.currentId())
    }

    @Test
    fun clearHistoryPreservesGuideWhileClearWipesAll() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        store.receive("guide|1|on")
        assertTrue(store.shouldShowGuide())
        store.receive("start|e1|${System.currentTimeMillis() + 30_000L}|HIGH")
        store.receive("end|e1|Delivered|5")

        store.clearHistory()
        assertEquals("", store.currentId())
        assertFalse(store.hasResult("e1"))
        assertTrue(store.shouldShowGuide())

        store.markGuideSeen()
        assertFalse(store.shouldShowGuide())
        store.clear()
        assertFalse(store.shouldShowGuide())
    }

    @Test
    fun pressureTriggerTextIsDirectionNeutralAndTerminalCodesMatch() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        val pressure = store.triggerText("PRESSURE")
        assertFalse(pressure.contains("Low", ignoreCase = true))
        assertEquals("Blood pressure alert", pressure)

        for (code in listOf("Delivered", "Failed", "Cancelled", "Expired", "Replaced by SOS", "Too late", "Practice complete", "Confirm on phone")) {
            assertTrue("expected terminal: $code", store.isTerminalStatus(code))
            assertFalse("expected final receipt: $code", store.canCheckStatus(code))
        }
        assertFalse(store.isTerminalStatus("Submitting"))
        assertTrue(store.canCheckStatus("Submitting"))
        assertTrue(store.canCheckStatus("Check delivery"))
    }

    @Test
    fun partialAndFailedSupersedeSentWithoutDowngrade() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()

        store.receive("end|m1|Submitted|2")
        store.receive("end|m1|Sent|3")
        assertEquals("Sent", store.resultCode("m1"))
        assertFalse(store.shouldOfferDialer("Sent"))

        store.receive("end|m1|Partial|4")
        assertEquals("Partial", store.resultCode("m1"))
        assertTrue(store.shouldOfferDialer("Partial"))

        // Late Sent must not downgrade Partial.
        store.receive("end|m1|Sent|3")
        assertEquals("Partial", store.resultCode("m1"))

        store.receive("end|m1|Failed|5")
        assertEquals("Failed", store.resultCode("m1"))
        store.receive("end|m1|Partial|4")
        assertEquals("Failed", store.resultCode("m1"))

        store.receive("end|m1|Delivered|6")
        assertEquals("Delivered", store.resultCode("m1"))
        store.receive("end|m1|Failed|5")
        assertEquals("Delivered", store.resultCode("m1"))
    }

    @Test
    fun rankZeroUnavailablePreservesActiveCountdownAndStartClearsStaleRankZero() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        store.clear()
        val due = System.currentTimeMillis() + 45_000L
        store.receive("start|active-1|$due|HIGH")
        val savedDue = store.activeDueMs()

        store.receive("end|active-1|Unavailable|0")
        assertEquals(savedDue, store.activeDueMs())
        assertFalse(store.hasResult("active-1"))

        store.receive("end|late-1|Unavailable|0")
        assertTrue(store.hasResult("late-1"))
        assertEquals("Unavailable", store.resultCode("late-1"))

        store.receive("start|late-1|$due|SOS")
        assertFalse(store.hasResult("late-1"))
        assertEquals("late-1", store.currentId())
    }

    @Test
    fun offAndWaitingForSettingsResolveLocalizedStrings() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchHelpStore(ctx, Activity::class.java)
        assertEquals("Off", store.statusText("Off"))
        assertEquals("Unlock phone to continue", store.statusText("Waiting for settings"))
        assertTrue(store.isTerminalStatus("Off"))
        assertFalse(store.canCheckStatus("Off"))
        assertTrue(store.shouldOfferDialer("Off"))
        assertTrue(store.shouldOfferDialer("Waiting for settings"))
        assertFalse(store.shouldStopGps("Delivered"))
        assertTrue(store.shouldStopGps("Confirm on phone"))
        assertTrue(store.shouldStopGps("Off"))
    }
}
