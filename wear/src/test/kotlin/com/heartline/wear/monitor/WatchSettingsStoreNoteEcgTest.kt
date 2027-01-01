// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.irn.IrnState
import com.heartline.shared.model.EcgNote
import com.heartline.shared.model.EcgResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchSettingsStoreNoteEcgTest {
    private lateinit var store: WatchSettingsStore
    private val alertMs = 1_000_000L
    private val initialRegularAtMs = alertMs + 60_000L
    private val followUpAtMs = alertMs + 120_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("monitor", Context.MODE_PRIVATE).edit().clear().commit()
        store = WatchSettingsStore(context)
    }

    private fun seedAlert(regularAtMs: Long? = null) {
        store.irnState = IrnState(lastAlertMs = alertMs, regularEcgAtMs = regularAtMs)
    }

    @Test
    fun regularSinusAndExtraBeatsWithoutPausesSetRegularEcgTimestamp() {
        seedAlert()
        store.noteEcg(EcgResult.SINUS_RHYTHM, EcgNote.NONE, initialRegularAtMs)
        assertEquals(initialRegularAtMs, store.irnState.regularEcgAtMs)

        seedAlert()
        store.noteEcg(EcgResult.FREQUENT_EXTRA_BEATS, EcgNote.EXTRA_BEATS_UPPER, initialRegularAtMs)
        assertEquals(initialRegularAtMs, store.irnState.regularEcgAtMs)
    }

    @Test
    fun neutralResultsNeitherSetNorClearRegularEcgTimestamp() {
        val neutralCases = listOf(
            EcgResult.SINUS_RHYTHM to EcgNote.PAUSES,
            EcgResult.FREQUENT_EXTRA_BEATS to EcgNote.PAUSES,
            EcgResult.POOR_RECORDING to EcgNote.NONE,
            EcgResult.INCONCLUSIVE to EcgNote.NOISY_RHYTHM,
            EcgResult.INCONCLUSIVE to EcgNote.SINUS_FAST,
            EcgResult.LOW_HEART_RATE to EcgNote.SINUS_SLOW,
        )
        for ((result, note) in neutralCases) {
            seedAlert(regularAtMs = null)
            store.noteEcg(result, note, followUpAtMs)
            assertNull("$result/$note must not set regularEcgAtMs", store.irnState.regularEcgAtMs)

            seedAlert(regularAtMs = initialRegularAtMs)
            store.noteEcg(result, note, followUpAtMs)
            assertEquals("$result/$note must preserve regularEcgAtMs", initialRegularAtMs, store.irnState.regularEcgAtMs)
        }
    }

    @Test
    fun afibHighRateNonSinusLowRateAndOtherInconclusiveClearRegularEcgTimestamp() {
        val clearingCases = listOf(
            EcgResult.AFIB_SIGNS to EcgNote.NONE,
            EcgResult.HIGH_HEART_RATE to EcgNote.RATE_ABOVE_150,
            EcgResult.HIGH_HEART_RATE to EcgNote.NONE,
            EcgResult.LOW_HEART_RATE to EcgNote.NONE,
            EcgResult.LOW_HEART_RATE to EcgNote.PAUSES,
            EcgResult.INCONCLUSIVE to EcgNote.IRREGULAR_PATTERN,
            EcgResult.INCONCLUSIVE to EcgNote.FAST_REGULAR,
            EcgResult.INCONCLUSIVE to EcgNote.NO_CLEAR_P_WAVE,
            EcgResult.INCONCLUSIVE to EcgNote.PAUSES,
            EcgResult.INCONCLUSIVE to EcgNote.NONE,
        )
        for ((result, note) in clearingCases) {
            seedAlert(regularAtMs = initialRegularAtMs)
            store.noteEcg(result, note, followUpAtMs)
            assertNull("$result/$note must clear regularEcgAtMs", store.irnState.regularEcgAtMs)
        }
    }
}
