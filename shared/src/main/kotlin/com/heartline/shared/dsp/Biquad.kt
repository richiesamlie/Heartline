// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Second-order IIR section (RBJ audio-EQ cookbook), Direct Form I. */
class Biquad private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    fun apply(input: FloatArray): FloatArray {
        val out = FloatArray(input.size)
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        // Start from a steady state on the first sample to avoid a large step transient.
        if (input.isNotEmpty()) {
            val dcGain = (b0 + b1 + b2) / (1 + a1 + a2)
            x1 = if (input[0].isFinite()) input[0].toDouble() else 0.0
            x2 = x1
            y1 = if (dcGain.isFinite()) x1 * dcGain else 0.0
            y2 = y1
        }
        for (i in input.indices) {
            val raw = input[i]
            val x = if (raw.isFinite()) raw.toDouble() else x1
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            out[i] = y.toFloat()
        }
        return out
    }

    /** Sample-by-sample state for live (causal) filtering. */
    inner class Stream {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        /** Sets the state as if [x] had been the input forever (no step transient). */
        fun settle(x: Double) {
            val finiteX = if (x.isFinite()) x else 0.0
            val dcGain = (b0 + b1 + b2) / (1 + a1 + a2)
            x1 = finiteX
            x2 = finiteX
            y1 = if (dcGain.isFinite()) finiteX * dcGain else 0.0
            y2 = y1
        }

        fun process(x: Double): Double {
            val finiteX = if (x.isFinite()) x else x1
            val y = b0 * finiteX + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = finiteX
            y2 = y1
            y1 = y
            return y
        }
    }

    fun stream() = Stream()

    companion object {
        private val Q_BUTTERWORTH = 1 / sqrt(2.0)

        private fun validateParams(freqHz: Double, fs: Double, q: Double) {
            require(fs.isFinite() && fs > 0.0) { "fs must be positive and finite, got $fs" }
            require(freqHz.isFinite() && freqHz > 0.0 && freqHz < fs / 2.0) {
                "frequency must be in (0, fs/2), got $freqHz for fs=$fs"
            }
            require(q.isFinite() && q > 0.0) { "q must be positive and finite, got $q" }
        }

        private fun make(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double): Biquad {
            require(a0.isFinite() && a0 != 0.0) { "a0 must be finite and non-zero, got $a0" }
            return Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        fun lowPass(cutoffHz: Double, fs: Double, q: Double = Q_BUTTERWORTH): Biquad {
            validateParams(cutoffHz, fs, q)
            val w = 2 * PI * cutoffHz / fs
            val alpha = sin(w) / (2 * q)
            val c = cos(w)
            return make((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + alpha, -2 * c, 1 - alpha)
        }

        fun highPass(cutoffHz: Double, fs: Double, q: Double = Q_BUTTERWORTH): Biquad {
            validateParams(cutoffHz, fs, q)
            val w = 2 * PI * cutoffHz / fs
            val alpha = sin(w) / (2 * q)
            val c = cos(w)
            return make((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
        }

        /**
         * The notch of scipy.signal.iirnotch (bandwidth w0/Q at −3 dB), for models whose reference
         * preprocessing uses it (ECGFounder). Slightly different from the cookbook [notch].
         */
        fun iirNotch(centerHz: Double, fs: Double, q: Double = 30.0): Biquad {
            validateParams(centerHz, fs, q)
            val w0 = 2 * PI * centerHz / fs
            val beta = kotlin.math.tan(w0 / q / 2)
            val gain = 1 / (1 + beta)
            val c = cos(w0)
            return Biquad(gain, -2 * gain * c, gain, -2 * gain * c, 2 * gain - 1)
        }

        fun notch(centerHz: Double, fs: Double, q: Double = 30.0): Biquad {
            validateParams(centerHz, fs, q)
            val w = 2 * PI * centerHz / fs
            val alpha = sin(w) / (2 * q)
            val c = cos(w)
            return make(1.0, -2 * c, 1.0, 1 + alpha, -2 * c, 1 - alpha)
        }
    }
}

/** Forward-backward filtering: zero phase, squared magnitude response. For offline analysis. */
fun FloatArray.filtFilt(vararg stages: Biquad): FloatArray {
    if (stages.isEmpty() || size < 2) return forwardFillNonFinite().copyOf()
    val finite = forwardFillNonFinite()
    // Even mirror reflection at both ends preserves bounds on pulsatile waves without inverted spikes.
    val pad = minOf(3 * (2 * stages.size + 1), size - 1)
    val padded = FloatArray(size + 2 * pad)
    for (i in 0 until pad) {
        padded[i] = finite[pad - i]
        padded[size + pad + i] = finite[size - 2 - i]
    }
    finite.copyInto(padded, pad)
    var x = padded
    for (s in stages) x = s.apply(x)
    x.reverse()
    for (s in stages) x = s.apply(x)
    x.reverse()
    return x.copyOfRange(pad, pad + size)
}

/** Forward-fills non-finite samples (leading non-finite -> 0f) without allocating when all are finite. */
internal fun FloatArray.forwardFillNonFinite(): FloatArray {
    if (all { it.isFinite() }) return this
    return FloatArray(size).also { out ->
        var last = 0f
        for (i in indices) {
            if (this[i].isFinite()) last = this[i]
            out[i] = last
        }
    }
}

/**
 * Checks that non-finite gaps in `[from, toExclusive)` stay small enough to forward-fill safely:
 * longest consecutive run `<= maxRun` and total non-finite share `<= maxShare`.
 */
internal fun FloatArray.hasAcceptableNonFiniteGaps(from: Int = 0, toExclusive: Int = size, maxRun: Int, maxShare: Double = 0.05): Boolean {
    val start = from.coerceIn(0, size)
    val end = toExclusive.coerceIn(start, size)
    val count = end - start
    if (count <= 0) return false
    var missing = 0
    var run = 0
    var longest = 0
    for (i in start until end) {
        if (!this[i].isFinite()) {
            missing++
            run++
            if (run > longest) longest = run
            if (longest > maxRun) return false
        } else {
            run = 0
        }
    }
    return missing.toDouble() / count <= maxShare
}
