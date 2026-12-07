// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.heart

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.logging.HLog
import com.heartline.wear.sensor.HrSource
import com.heartline.wear.sensor.SensorException
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.diag.RawCapture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn

data class HeartRateState(
    val bpm: Int? = null,
    val recent: List<Int> = emptyList(),
    val onBody: Boolean = true,
    val error: SensorProblem? = null,
)

/** Live heart rate while the screen is open; the tracker stops when nobody is subscribed. */
class HeartRateViewModel(source: HrSource) : ViewModel() {
    /** Every heart-rate value (and IBI) while the screen is open. */
    private val raw = RawCapture.begin("heart_rate")
    private val attempts = MutableStateFlow(0)

    fun retry() {
        attempts.value++
    }

    override fun onCleared() {
        RawCapture.end(raw, notes = mapOf("last" to state.value.toString()))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<HeartRateState> = attempts.flatMapLatest {
        source.stream()
            .runningFold(HeartRateState()) { acc, sample ->
                if (!sample.onBody) {
                    acc.copy(onBody = false, error = null)
                } else if (sample.bpm <= 0) {
                    acc
                } else {
                    HeartRateState(sample.bpm, (acc.recent + sample.bpm).takeLast(60), onBody = true, error = null)
                }
            }
            .catch { e ->
                HLog.w("Heartline/Measure", "live heart rate stream failed", e)
                val problem = (e as? SensorException)?.problem ?: SensorProblem.NOT_SUPPORTED
                emit(HeartRateState(error = problem))
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(2_000), HeartRateState())
}
