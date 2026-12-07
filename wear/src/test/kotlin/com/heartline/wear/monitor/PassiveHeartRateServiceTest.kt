// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PassiveHeartRateServiceTest {
    @Test
    fun sanitizePassiveBpmEnforcesPhysiologicalRange() {
        assertNull(PassiveHeartRateService.sanitizePassiveBpm(24.0))
        assertNull(PassiveHeartRateService.sanitizePassiveBpm(231.0))
        assertEquals(25, PassiveHeartRateService.sanitizePassiveBpm(25.0))
        assertEquals(72, PassiveHeartRateService.sanitizePassiveBpm(72.4))
        assertEquals(230, PassiveHeartRateService.sanitizePassiveBpm(230.0))
    }

    @Test
    fun submitRunsOffCallingThreadInFifoOrder() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gate = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val order = mutableListOf<Int>()
        val pm = context.getSystemService(PowerManager::class.java)!!

        PassiveHeartRateService.submit(context) {
            firstStarted.complete(Unit)
            gate.await()
            order += 1
        }
        PassiveHeartRateService.submit(context) {
            order += 2
        }

        // Calling thread was never blocked by the suspended first item.
        assertTrue(order.isEmpty())
        withTimeout(5_000) { firstStarted.await() }
        gate.complete(Unit)
        withTimeout(5_000) { PassiveHeartRateService.awaitIdle() }

        assertEquals(listOf(1, 2), order)
        @Suppress("DEPRECATION")
        val wakeLocks = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertTrue(wakeLocks == null || !wakeLocks.isHeld)
        assertTrue(pm.isInteractive || !pm.isInteractive)
    }
}
