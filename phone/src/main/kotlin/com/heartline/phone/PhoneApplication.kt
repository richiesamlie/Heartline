// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import com.heartline.logging.HLog
import android.app.Application
import com.heartline.phone.data.BpRepository
import com.heartline.phone.link.PhoneStatusPublisher
import com.heartline.phone.notify.Reminders
import com.heartline.phone.update.UpdateDownloadWorker
import com.heartline.phone.update.UpdateWorker
import com.heartline.phone.update.UpdateRepository
import com.heartline.phone.update.Updater
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.shared.diag.Redactor
import com.heartline.shared.ecg.RhythmModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import com.heartline.phone.widget.WidgetUpdater
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.di.APP_SCOPE
import com.heartline.phone.di.phoneModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class PhoneApplication : Application() {
    /** Removes the sample records, alert, heart-rate history and BP calibration older debug builds seeded. */
    private suspend fun purgeDemoData() {
        val records = get<RecordRepository>().deleteDemo()
        val bp = get<BpRepository>()
        val calibrations = bp.deleteDemo()
        get<HeartRepository>().deleteDemoData()
        HLog.i("Heartline/Data", "purged demo data: records=$records calibrations=$calibrations")
        if (calibrations > 0) bp.resendCalibration(orNull = true)
    }

    override fun onCreate() {
        super.onCreate()
        HLog.init(this, HLog.PHONE_BUDGET_BYTES)
        RhythmModel.onLoadFailure = { HLog.w("Heartline/ECG", "ECG model ${it.path} unavailable: ${it.reason}", it.error) }
        RhythmModel.loadFailures().forEach { HLog.w("Heartline/ECG", "ECG model ${it.path} unavailable: ${it.reason}", it.error) }
        startKoin {
            androidContext(this@PhoneApplication)
            modules(phoneModule)
        }
        HLog.i("Heartline/App", "phone app ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}) on ${android.os.Build.MODEL}, API ${android.os.Build.VERSION.SDK_INT}")
        val scope = get<CoroutineScope>(APP_SCOPE)
        scope.launch {
            val settings = get<SettingsRepository>()
            if (settings.claimDemoPurge()) purgeDemoData()
        }
        get<PhoneStatusPublisher>().start(scope)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val link = get<com.heartline.datalayer.DataLayerTransport>()
            if (link.needsRetry) link.recovering.trySend(Unit)
            for (signal in link.recovering) {
                var delayMs = 5_000L
                while (true) {
                    kotlinx.coroutines.delay(maxOf(link.waitMs, delayMs))
                    try {
                        if (link.probe() == com.heartline.shared.sync.PeerProbe.REACHABLE) {
                            link.retryAcks()
                            get<com.heartline.phone.data.ErasureQueue>().retry()
                            val sender = get<com.heartline.shared.sync.PhoneSyncSender>()
                            sender.sendStatus(get<PhoneStatusPublisher>().current())
                            sender.sendSettings(get<SettingsRepository>().current())
                            get<ProfileRepository>().resend()
                            get<BpRepository>().resendCalibration(orNull = true)
                            get<com.heartline.phone.sleep.SleepMlEvaluator>().latestStagedSummary()?.let {
                                sender.sendSleepSummary(it)
                            }
                            link.recovering.tryReceive()
                            if (!link.needsRetry) break
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        HLog.w("Heartline/Link", "Recovery failed: ${error.javaClass.simpleName}")
                    }
                    if (!link.needsRetry) break
                    delayMs = if (link.waitMs > 0L) link.waitMs else (delayMs * 2).coerceAtMost(300_000L)
                }
            }
        }
        get<WidgetUpdater>().start(scope)
        scope.launch { Reminders.sync(this@PhoneApplication, get<SettingsRepository>().current()) }
        UpdateWorker.schedule(this, enabled = BuildConfig.UPDATER)
        scope.launch {
            get<UpdateRepository>().recordInstalled()
            // Deletes the downloaded update once it's installed.
            get<Updater>().cleanUp { UpdateDownloadWorker.isActive(this@PhoneApplication) }
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            listOf("reports", "exports").forEach { dirName ->
                com.heartline.phone.export.pruneCacheDir(java.io.File(cacheDir, dirName))
            }
        }
        // Diagnostic logs: on for beta users, stable users are asked; names never reach the file.
        val profiles = get<ProfileRepository>()
        val diagnostics = get<DiagnosticsRepository>()
        scope.launch {
            HLog.setRedactor(Redactor.of(runCatching { profiles.profile.first() }.getOrNull()))
            diagnostics.start(scope)
            profiles.profile.onEach { HLog.setRedactor(Redactor.of(it)) }.launchIn(scope)
            get<com.heartline.phone.data.ErasureQueue>().retry()
            get<com.heartline.phone.notify.AlertDispatcher>().resumePending()
        }
        scope.launch {
            try {
                get<com.heartline.phone.emergency.EmergencyCenter>().recover()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HLog.w("Heartline/Emergency", "Recovery failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            evictMlModelsAsync("trimMemory($level)")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        evictMlModelsAsync("lowMemory")
    }

    private fun evictMlModelsAsync(reason: String) {
        val scope = org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<CoroutineScope>(APP_SCOPE) ?: return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.heartline.phone.ml.MlModelRegistry.evictAll(reason)
        }
    }
}
