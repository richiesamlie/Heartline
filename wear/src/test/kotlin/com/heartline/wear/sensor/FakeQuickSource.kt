// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor

import com.heartline.shared.model.Metric
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.profile.UserProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.random.Random

/** Plays a plausible measurement for tests without sensors. */
class FakeQuickSource(
    override val metric: Metric,
    override val seconds: Int,
    private val tickMs: Long = 250,
    private val result: (UserProfile?) -> RecordSummary,
) : QuickSource {
    override val kind = RecordKind.entries.first { it.metric == metric }

    override fun measure(profile: UserProfile?): Flow<QuickEvent> = flow {
        // Four progress updates per simulated second; [tickMs] sets the real pace (250 ms = real time).
        val ticks = seconds * 4
        for (i in 1..ticks) {
            delay(tickMs)
            emit(QuickEvent.Progress(i.toFloat() / ticks, if (i in ticks / 3 until ticks / 3 + 2) QuickHint.HOLD_STILL else null))
            if (i % 4 == 0 && metric != Metric.SKIN_TEMPERATURE) emit(QuickEvent.Live(66 + (i / 4) % 5, if (metric == Metric.STRESS) 38.0 + i % 7 else null))
        }
        emit(QuickEvent.Result(result(profile)))
    }

    companion object {
        private val random = Random(5)

        fun all(tickMs: Long = 250): List<QuickSource> = listOf(
            FakeQuickSource(Metric.SPO2, 30, tickMs) { RecordSummary.Spo2(96 + random.nextInt(0, 3), 64, lowConfidence = false) },
            FakeQuickSource(Metric.SKIN_TEMPERATURE, 10, tickMs) { RecordSummary.SkinTemperature(33.2f + random.nextFloat(), 24.5f) },
            FakeQuickSource(Metric.BODY_COMPOSITION, 15, tickMs) { profile ->
                val weight = profile?.weightKg?.takeIf { it > 0 } ?: 70f
                RecordSummary.BodyComposition(
                    bodyFatPercent = 21.4f,
                    skeletalMuscleKg = weight * 0.42f,
                    bodyWaterKg = weight * 0.55f,
                    bmrKcal = 1520,
                    weightKg = weight,
                    heightCm = profile?.heightCm?.takeIf { it > 0 },
                    bodyFatMassKg = weight * 0.214f,
                    skeletalMusclePercent = 42f,
                    fatFreeMassKg = weight * 0.786f,
                    fatFreePercent = 78.6f,
                    impedanceOhm = 486f,
                    phaseAngleDeg = -6.4f,
                )
            },
        )
    }
}
