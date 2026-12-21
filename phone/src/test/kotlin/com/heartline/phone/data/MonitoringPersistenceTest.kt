// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.MonitorSettings
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MonitoringPersistenceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun setupChoicesAndConcurrentEditsPersistAcrossReopenAndPreserveSleepGoal() = runBlocking {
        val dir = File(context.cacheDir, "monitoring-persist-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = dsScope) { File(dir, "settings.preferences_pb") }
            val store = SettingsRepository(dataStore) { 50L }
            store.step(3)
            val setup = store.update(completeSetup = true) { it.withMonitoring(false).copy(sleepGoalMinutes = 450) }
            val reopened = SettingsRepository(dataStore) { 50L }
            assertFalse(reopened.current().heartMonitoring)
            assertEquals(4, reopened.introduction.first())
            assertEquals(MonitorSettings.SETUP_VERSION, reopened.monitoringSetupVersion.first())
            assertEquals(450, reopened.current().sleepGoalMinutes)

            reopened.applyRemote(setup, echo = true)
            assertEquals(setup.updatedAtMs, reopened.confirmedRevision.first())

            val sleep = launch { reopened.update { it.copy(sleepStartMinute = 1355) } }
            val oxygen = launch { store.update { it.copy(spo2EveryMinutes = 30) } }
            sleep.join()
            oxygen.join()

            assertFalse(store.applyRemote(setup, echo = true))
            assertNull(store.confirmedRevision.first())
            assertTrue(store.applyRemote(setup.copy(updatedAtMs = 100L, haptics = !setup.haptics, sleepGoalMinutes = 480)))

            val saved = reopened.current()
            assertEquals(1355, saved.sleepStartMinute)
            assertEquals(30, saved.spo2Interval)
            assertEquals(!setup.haptics, saved.haptics)
            // Phone's sleep goal preference survives incoming watch settings.
            assertEquals(450, saved.sleepGoalMinutes)
            assertNull(store.confirmedRevision.first())

            reopened.applyRemote(saved, echo = true)
            assertEquals(saved.updatedAtMs, store.confirmedRevision.first())

            val local = store.update { it.copy(sleepEndMinute = 395) }
            val simultaneous = saved.copy(stressMonitoring = !saved.stressMonitoring, updatedAtMs = local.updatedAtMs)
            assertTrue(reopened.applyRemote(simultaneous, echo = true))

            val resolved = reopened.current()
            assertTrue(resolved.updatedAtMs > simultaneous.updatedAtMs)
            assertEquals(395, resolved.sleepEndMinute)
            assertEquals(simultaneous.stressMonitoring, resolved.stressMonitoring)
            assertEquals(450, resolved.sleepGoalMinutes)

            store.showEmergencyShortcut(true)
            assertTrue(reopened.emergencyShortcut.first())
            assertEquals(resolved, reopened.current())
        } finally {
            dsScope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }
}
