// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.heart

import com.heartline.shared.hr.HrSample
import com.heartline.wear.sensor.HrSource
import com.heartline.wear.sensor.SensorException
import com.heartline.wear.sensor.SensorProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HeartRateViewModelTest {
    @Before
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun streamFailureExposesErrorAndRetryResubscribes() = runBlocking {
        var attempt = 0
        val source = object : HrSource {
            override fun stream() = flow {
                attempt++
                if (attempt == 1) {
                    throw SensorException(SensorProblem.PERMISSION)
                }
                emit(HrSample(1_000L, 72, emptyList()))
            }
        }
        val vm = HeartRateViewModel(source)
        val errored = withTimeout(5_000) { vm.state.first { it.error != null } }
        assertEquals(SensorProblem.PERMISSION, errored.error)

        vm.retry()
        val recovered = withTimeout(5_000) { vm.state.first { it.bpm == 72 } }
        assertNull(recovered.error)
        assertEquals(72, recovered.bpm)
    }
}
