// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.heartline.shared.hr.MonitorSettings
import com.heartline.wear.monitor.WatchSettingsStore
import com.heartline.wear.sensor.FakeSensorGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WatchSettingsViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun needsBackgroundPermissionReflectsMonitoringAndRefreshes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = WatchSettingsStore(context)
        var granted = false
        val vm = WatchSettingsViewModel(
            gateway = FakeSensorGateway(),
            settings = store,
            hasBackgroundPermission = { granted },
        )

        assertTrue(vm.state.first { it.needsBackgroundPermission }.needsBackgroundPermission)

        granted = true
        vm.refreshPermission()
        assertFalse(vm.state.first { !it.needsBackgroundPermission }.needsBackgroundPermission)

        granted = false
        vm.refreshPermission()
        assertTrue(vm.state.first { it.needsBackgroundPermission }.needsBackgroundPermission)

        store.offer(MonitorSettings(updatedAtMs = 1L, backgroundHeartRate = false).withMonitoring(false))
        assertFalse(vm.state.first { !it.needsBackgroundPermission }.needsBackgroundPermission)
    }
}
