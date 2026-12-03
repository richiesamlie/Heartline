// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor

import com.heartline.shared.sample.SyntheticPpg
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Synthetic PPG for tests. Each measurement gets its own noise ([seed], then seed + 1, …),
 * the same sequence every run, so tests are repeatable.
 */
class FakePpgSource(
    private val heartRateBpm: Double = 68.0,
    private val stiffness: Double = 0.5,
    private val chunkDelayMs: Long = 50,
    private val seed: Int = 1,
) : PpgSource {
    private var streams = 0

    override fun stream(): Flow<PpgChunk> = flow {
        val signal = SyntheticPpg.generate(40.0, heartRateBpm, stiffness, seed = seed + streams++)
        var offset = 0
        while (offset + CHUNK <= signal.size) {
            emit(PpgChunk(signal.copyOfRange(offset, offset + CHUNK), contact = true))
            offset += CHUNK
            delay(chunkDelayMs)
        }
    }

    private companion object {
        const val CHUNK = 5
    }
}
