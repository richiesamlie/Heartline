// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.dsp

import kotlin.math.abs

/** Min/max-preserving decimation so R peaks survive downsampling. */
fun decimate(samples: FloatArray, target: Int): FloatArray {
    if (target <= 0 || samples.isEmpty()) return FloatArray(0)
    if (samples.size <= target) return samples
    if (target == 1) {
        return floatArrayOf(samples.filter { it.isFinite() }.maxByOrNull { abs(it) } ?: 0f)
    }
    val buckets = target / 2
    val bucket = samples.size.toFloat() / buckets
    val out = FloatArray(buckets * 2)
    for (b in 0 until buckets) {
        val from = (b * bucket).toInt().coerceIn(0, samples.size - 1)
        val to = ((b + 1) * bucket).toInt().coerceIn(from + 1, samples.size)
        var mn = Float.MAX_VALUE
        var mx = -Float.MAX_VALUE
        var mnI = from
        var mxI = from
        var found = false
        for (i in from until to) {
            val v = samples[i]
            if (!v.isFinite()) continue
            found = true
            if (v < mn) {
                mn = v
                mnI = i
            }
            if (v > mx) {
                mx = v
                mxI = i
            }
        }
        if (!found) {
            out[2 * b] = 0f
            out[2 * b + 1] = 0f
        } else {
            out[2 * b] = if (mnI < mxI) mn else mx
            out[2 * b + 1] = if (mnI < mxI) mx else mn
        }
    }
    return out
}
