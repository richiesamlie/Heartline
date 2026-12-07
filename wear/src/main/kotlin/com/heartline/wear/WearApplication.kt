// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear

import com.heartline.logging.HLog
import android.app.Application
import com.heartline.wear.di.wearModule
import com.heartline.wear.di.APP_SCOPE
import com.heartline.wear.monitor.BackgroundMonitoring
import com.heartline.wear.monitor.Charging
import com.heartline.wear.monitor.PowerGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.heartline.wear.monitor.WatchSettingsStore
import org.koin.android.ext.android.get
import com.heartline.wear.sync.SyncWorker
import com.heartline.shared.diag.LogOffload
import com.heartline.shared.diag.Redactor
import com.heartline.shared.ecg.RhythmModel
import com.heartline.wear.diag.RawCapture
import kotlinx.coroutines.Dispatchers
import com.heartline.wear.quick.WatchProfileStore
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class WearApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Each finished log segment and raw sensor session moves to the phone, keeping room here.
        HLog.init(this, HLog.WATCH_BUDGET_BYTES) { offloadSoon() }
        RhythmModel.onLoadFailure = { HLog.w("Heartline/ECG", "ECG model ${it.path} unavailable: ${it.reason}", it.error) }
        RhythmModel.loadFailures().forEach { HLog.w("Heartline/ECG", "ECG model ${it.path} unavailable: ${it.reason}", it.error) }
        RawCapture.init(this, BuildConfig.VERSION_NAME) { offloadSoon() }
        startKoin {
            androidContext(this@WearApplication)
            modules(wearModule)
        }
        val profileStore = get<WatchProfileStore>()
        HLog.setRedactor(Redactor.of(profileStore.profile.value))
        HLog.i(
            "Heartline/App",
            "watch app ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}) " +
                "on ${android.os.Build.MODEL}, API ${android.os.Build.VERSION.SDK_INT}",
        )
        // Deliver anything left over from a previous session without waking WorkManager when idle.
        val scope = get<CoroutineScope>(APP_SCOPE)
        scope.launch(Dispatchers.IO) {
            runCatching { get<com.heartline.wear.data.WatchRecordStore>().sweepOrphans() }
                .onFailure { HLog.w("Heartline/App", "orphan sweep failed", it) }
            if (SyncWorker.hasPendingWork(this@WearApplication, get())) SyncWorker.enqueue(this@WearApplication, replace = false)
        }
        val settings = get<WatchSettingsStore>().settings.value
        BackgroundMonitoring.registerPowerStateObserver(this)
        scope.launch { BackgroundMonitoring.sync(this@WearApplication, settings) }
        get<com.heartline.wear.tile.TileUpdates>().start(scope)
        // Diagnostic logging follows the phone's choice (synced settings); names never reach the file.
        get<WatchSettingsStore>().settings.onEach {
            HLog.configure(it.diagnosticLogs)
            RawCapture.setEnabled(it.diagnosticLogs)
        }.launchIn(scope)
        get<WatchProfileStore>().profile.onEach { HLog.setRedactor(Redactor.of(it)) }.launchIn(scope)
        scope.launch {
            get<com.heartline.wear.update.WatchUpdateStore>().recordInstalled()
            get<com.heartline.wear.update.WatchUpdater>().cleanUp()
        }
        // The hello handshake (status, settings, calibration, profile) runs from the setup gate on every app start.
    }

    private fun offloadSoon() {
        if (PowerGuard.shouldThrottleActiveMonitoring(this) && !Charging.isCharging(this)) return
        runCatching { get<CoroutineScope>(APP_SCOPE).launch(Dispatchers.IO) { get<LogOffload>().run() } }
    }
}
