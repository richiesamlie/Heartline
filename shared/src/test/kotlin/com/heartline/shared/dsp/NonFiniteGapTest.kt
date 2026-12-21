// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.dsp

import com.heartline.shared.bp.PapageiInput
import com.heartline.shared.ecg.EcgFounderInput
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NonFiniteGapTest {
    @Test
    fun gapHelperRejectsLongRunsAndHighMissingShare() {
        val good = FloatArray(1000) { i -> if (i == 100 || i == 500) Float.NaN else sin(2 * PI * i / 100.0).toFloat() }
        assertTrue(good.hasAcceptableNonFiniteGaps(maxRun = 25, maxShare = 0.05))

        val longRun = good.copyOf().apply { for (i in 200 until 230) this[i] = Float.NaN }
        assertFalse(longRun.hasAcceptableNonFiniteGaps(maxRun = 25, maxShare = 0.05))

        val tooManyIsolated = FloatArray(100) { i -> if (i % 10 == 0) Float.NaN else 1f }
        assertFalse(tooManyIsolated.hasAcceptableNonFiniteGaps(maxRun = 25, maxShare = 0.05))
    }

    @Test
    fun papageiRejectsPartialMultiSecondDropoutButAcceptsSingleGlitch() {
        val fs = 100
        val clean = FloatArray(10 * fs) { i -> sin(2 * PI * 1.2 * i / fs).toFloat() }
        val singleGlitch = clean.copyOf().apply { this[250] = Float.NaN }
        val partialDropout = clean.copyOf().apply { for (i in 300 until 1000) this[i] = Float.NaN }

        assertEquals(1, PapageiInput.segments(singleGlitch, fs).size)
        assertTrue(PapageiInput.segments(partialDropout, fs).isEmpty())

        // Window 1 clean, window 2 dropped -> only window 1 is returned.
        val twoWindows = FloatArray(20 * fs) { i ->
            if (i >= 1300) Float.NaN else sin(2 * PI * 1.2 * i / fs).toFloat()
        }
        assertEquals(1, PapageiInput.segments(twoWindows, fs).size)
    }

    @Test
    fun ecgFounderRejectsPartialMultiSecondDropoutButAcceptsIsolatedSamples() {
        val fs = 500
        val clean = FloatArray(10 * fs) { i -> sin(2 * PI * 1.1 * i / fs).toFloat() }
        val singleGlitch = clean.copyOf().apply {
            this[100] = Float.NaN
            this[2000] = Float.POSITIVE_INFINITY
        }
        val partialDropout = clean.copyOf().apply { for (i in 1500 until 5000) this[i] = Float.NaN }

        assertEquals(1, EcgFounderInput.windows(singleGlitch, fs).size)
        assertTrue(EcgFounderInput.windows(partialDropout, fs).isEmpty())
    }
}
