// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.di

import android.content.Intent
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.InternalEntryActivity
import com.heartline.phone.update.ReleaseSource
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.diag.PhoneLogExporter
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.diag.WatchLogArchive
import com.heartline.phone.sync.WatchLogInbox
import com.heartline.phone.update.UpdateRepository
import com.heartline.phone.update.Updater
import com.heartline.datalayer.DataLayerTransport
import com.heartline.datalayer.RemoteOpener
import com.heartline.phone.link.PhoneStatusPublisher
import com.heartline.phone.link.WatchOpener
import com.heartline.phone.notify.Reminders
import com.heartline.phone.ui.WatchLinkViewModel
import com.heartline.phone.R
import com.heartline.phone.data.HeartlineDatabase
import com.heartline.phone.bp.BpDatasetExporter
import com.heartline.phone.bp.BpRefiner
import com.heartline.phone.bp.PapageiEmbedder
import com.heartline.phone.ecg.EcgSecondOpinion
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.ErasureQueue
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.data.PrivacyManager
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.export.DataExporter
import com.heartline.phone.heart.PosturalAlertEvaluator
import com.heartline.phone.sync.HeartIngestionCoordinator
import com.heartline.phone.sync.RecordIngestionCoordinator
import com.heartline.phone.ui.onboarding.OnboardingViewModel
import com.heartline.phone.ui.OpenOnWatchViewModel
import com.heartline.phone.ui.body.BodyCompositionViewModel
import com.heartline.phone.ui.metric.MetricDetailViewModel
import com.heartline.phone.ui.profile.ProfileViewModel
import com.heartline.phone.ui.bp.BpHomeViewModel
import com.heartline.phone.ui.bp.CalibrationViewModel
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.format.RecordFormatter
import com.heartline.phone.notify.PhoneNotifier
import com.heartline.phone.qs.HeartlineQsTile
import com.heartline.phone.ui.heart.AlertsViewModel
import com.heartline.phone.ui.heart.HeartRateViewModel
import com.heartline.phone.data.WaveStore
import com.heartline.phone.report.EcgReportBuilder
import com.heartline.phone.ui.ecg.EcgDetailViewModel
import com.heartline.phone.ui.ecg.EcgListViewModel
import com.heartline.phone.ui.home.HomeViewModel
import com.heartline.phone.ui.diagnostics.DiagnosticsViewModel
import com.heartline.phone.ui.legal.BundledDoc
import com.heartline.phone.ui.measure.MeasureViewModel
import com.heartline.phone.ui.settings.SettingsViewModel
import com.heartline.phone.ui.update.UpdatesViewModel
import com.heartline.phone.ui.update.WhatsNewViewModel
import com.heartline.phone.ui.update.WorkManagerDownloads
import com.heartline.shared.bp.MorphologyEmbedder
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.PhoneSyncSender
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.SyncMessageQueue
import com.heartline.shared.sync.SyncTransport
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.RecordKind
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.module

val APP_SCOPE = named("appScope")

/** The phone keeps up to this much of the watch's moved log segments and raw sessions. */
private const val WATCH_ARCHIVE_BYTES = 300L * 1024 * 1024

/** Raw blood-pressure session logs (filesDir). */
private const val BP_SESSIONS = "bp-sessions"

val phoneModule = module {
    single(APP_SCOPE) {
        val handler = CoroutineExceptionHandler { _, e -> HLog.e("Heartline/App", "uncaught coroutine failure", e) }
        CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
    }
    single { SyncMessageQueue(get(APP_SCOPE)) { HLog.w("Heartline/Sync", "queued message failed", it) } }
    single { HeartlineDatabase.create(androidContext()) }
    single { ErasureQueue(androidContext()) }
    single { com.heartline.phone.data.EmergencyRepository(get<HeartlineDatabase>()) }
    single {
        com.heartline.phone.emergency.EmergencyIntents.openHelpFactory = { ctx, history, practice, delivery ->
            Intent(ctx, com.heartline.phone.ui.emergency.EmergencyActivity::class.java)
                .putExtra("history", history)
                .putExtra("practice", practice)
                .putExtra("delivery", delivery)
                .apply {
                    if (ctx !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                }
        }
        com.heartline.phone.emergency.EmergencyCenter(
            app = androidContext(),
            repository = get(),
            profiles = get(),
            settings = get(),
            transport = get(),
            scope = get(APP_SCOPE),
            overlay = if (BuildConfig.DIRECT_SMS) {
                com.heartline.phone.ui.emergency.AlertOverlay(androidContext(), get(APP_SCOPE))
            } else {
                com.heartline.phone.emergency.CountdownOverlay.NOOP
            },
            sendWatchGpsRequest = { peer, payload, onFailure ->
                get<DataLayerTransport>().sendToPeerAsync(peer, Protocol.HELP_GPS_REQUEST, payload, onFailure)
            },
        )
    }
    single {
        PrivacyManager(
            context = androidContext(),
            scope = get(APP_SCOPE),
            queue = get(),
            records = get(),
            heart = get(),
            bp = get(),
            settings = get(),
            profile = get(),
            diagnostics = get(),
            updates = get(),
            sync = { get() },
            onDeleteEmergencyReading = { id -> get<com.heartline.phone.emergency.EmergencyCenter>().removeReading(id) },
            onEraseEmergency = { reset -> get<com.heartline.phone.emergency.EmergencyCenter>().erase(reset) },
            onClearSleepCache = { get<com.heartline.phone.sleep.SleepMlEvaluator>().clearCache() },
            onClearPendingAcks = { get<DataLayerTransport>().clearAcks() },
            onCancelWork = { reset ->
                com.heartline.phone.sync.RecordEnrichmentWorker.cancelAll(androidContext())
                com.heartline.phone.healthconnect.HealthConnectSyncWorker.cancelAll(androidContext())
                if (reset) com.heartline.phone.update.UpdateDownloadWorker.cancel(androidContext())
            },
            onCancelRecordWork = { id ->
                com.heartline.phone.healthconnect.HealthConnectSyncWorker.cancelRecord(androidContext(), id)
            },
            onDeleteHealthConnectRecord = { record ->
                get<com.heartline.phone.healthconnect.HealthConnectSyncManager>().deleteRecord(record)
            },
            onEraseHealthConnect = { reset ->
                get<com.heartline.phone.healthconnect.HealthConnectSyncManager>().deleteAll(resetPrefs = reset)
            },
        )
    }
    single { get<HeartlineDatabase>().records() }
    single { WaveStore(androidContext().filesDir) }
    single { RecordRepository(get(), get()) }
    single { DataLayerTransport(androidContext(), Protocol.CAPABILITY_WATCH) } bind SyncTransport::class
    single { PhoneSyncSender(get(), get<RecordRepository>()) }
    single {
        PhoneNotifier(androidContext()) { uri ->
            if (uri == null) {
                Intent(androidContext(), InternalEntryActivity::class.java)
            } else {
                Intent(Intent.ACTION_VIEW, uri, androidContext(), InternalEntryActivity::class.java)
            }
        }
    }
    single {
        EcgSecondOpinion.fromAssets(
            androidContext(),
            idleScope = get(APP_SCOPE),
            isPacemaker = {
                get<SettingsRepository>().monitor.first().health.device ||
                    get<BpRepository>().calibration.first()?.profile?.pacemaker == true
            },
        )
    }
    single { SettingsRepository(androidContext()) }
    single { UpdateRepository(androidContext(), BuildConfig.VERSION_NAME) }
    single { ReleaseSource("Heartline/${BuildConfig.VERSION_NAME} (Android)") }
    single { Updater(androidContext(), get(), get(), BuildConfig.VERSION_NAME, enabled = BuildConfig.UPDATER) }
    single { ProfileRepository(androidContext(), get()) }
    single { get<HeartlineDatabase>().heart() }
    single {
        HeartRepository(
            get(),
            onRead = { get<com.heartline.phone.notify.AlertDispatcher>().dismiss(it) },
            persistAlert = { alert, insert -> get<com.heartline.phone.emergency.EmergencyCenter>().store(alert, insert) },
        )
    }
    single {
        com.heartline.phone.notify.AlertDispatcher(
            heart = get(),
            notifier = get(),
            features = get(),
            settings = get(),
            scope = get(APP_SCOPE),
            transport = get(),
        )
    }
    single {
        val sender = get<PhoneSyncSender>()
        val context = androidContext()
        com.heartline.phone.sleep.SleepMlEvaluator.fromAssets(
            context,
            get(),
            idleScope = get(APP_SCOPE),
            onNightStaged = { summary -> sender.sendSleepSummary(summary) },
            onDayStaged = { day ->
                if (get<com.heartline.phone.healthconnect.HealthConnectSyncManager>().shouldSync()) {
                    com.heartline.phone.healthconnect.HealthConnectSyncWorker.enqueueSleepDay(context, day)
                }
            },
        )
    }
    single {
        val settings = get<SettingsRepository>()
        val profiles = get<ProfileRepository>()
        val records = get<RecordRepository>()
        PosturalAlertEvaluator(
            heart = get(),
            settings = { settings.monitor.first() },
            age = { profiles.profile.first()?.age() },
            symptomTimes = { from ->
                // Symptoms are tagged on ECGs: how the wearer felt when they took one.
                records.since(RecordKind.ECG, from)
                    .filter { r -> (r.summary as? RecordSummary.Ecg)?.symptoms?.any { it in HeartRepository.FELT } == true }
                    .map { it.startedAtMs }
            },
            dispatchAlerts = true,
        )
    }
    single {
        val settings = get<SettingsRepository>()
        val updates = get<UpdateRepository>()
        val dispatcher = get<com.heartline.phone.notify.AlertDispatcher>()
        val context = androidContext()
        HeartIngestionCoordinator(
            heart = get(),
            evaluator = get(),
            sleepEvaluator = get(),
            onLimits = settings::saveHeartLimits,
            onVitalsLimits = settings::saveVitalsLimits,
            onStressLimits = settings::saveStressLimits,
            watchVersion = { updates.prefs.first().watchVersion },
            posturalScope = get(APP_SCOPE),
            onAlertId = dispatcher::dispatch,
            onBatchStored = {
                if (get<com.heartline.phone.healthconnect.HealthConnectSyncManager>().shouldSync()) {
                    com.heartline.phone.healthconnect.HealthConnectSyncWorker.enqueueRecent(context)
                }
            },
        )
    }
    single { RemoteLogs(send = get<PhoneSyncSender>()::requestLogs) }
    // The watch's finished log segments and raw sensor sessions, moved here as they're done.
    single { WatchLogArchive(java.io.File(androidContext().filesDir, "watch-logs"), WATCH_ARCHIVE_BYTES) }
    single { WatchLogInbox(get(), canStore = { get<ErasureQueue>().canStoreLogs() }, ack = get<PhoneSyncSender>()::ackArchive) }
    single {
        DiagnosticsRepository(
            androidContext(),
            get(),
            get(),
            BuildConfig.VERSION_NAME,
            get(),
            sendSettings = get<PhoneSyncSender>()::sendSettings,
            archive = get(),
            queue = get(),
        )
    }
    single { get<HeartlineDatabase>().bp() }
    single {
        BpRepository(
            get(),
            get(),
            sessionsDir = java.io.File(androidContext().filesDir, BP_SESSIONS),
            sender = get(),
        )
    }
    single { BpDatasetExporter(get(), get()) }
    single {
        PhoneLogExporter(
            androidContext(),
            get(),
            get(),
            get(),
            archive = get(),
            records = get(),
            bpSessions = java.io.File(androidContext().filesDir, BP_SESSIONS),
            bpExporter = get(),
            heart = get(),
            linkReport = {
                val center = get<com.heartline.phone.emergency.EmergencyCenter>()
                val state = runCatching { center.readiness(center.config()).name }.getOrDefault("UNAVAILABLE")
                val smsStatus = if (BuildConfig.DIRECT_SMS) {
                    val smsGranted = androidContext().checkSelfPermission(android.Manifest.permission.SEND_SMS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    "SEND_SMS granted=$smsGranted"
                } else {
                    "directSms=disabled"
                }
                get<DataLayerTransport>().diagnosticsForLog() + " · Emergency: $state · $smsStatus"
            },
        )
    }
    single {
        // PaPaGei is loaded on first use (only once there are enough cuff checks to train on)
        // and wrapped in a stable delegate so idle/trim eviction cleanly releases the native session.
        val papagei = com.heartline.phone.ml.RetryableHolder(
            idleTimeoutMs = com.heartline.phone.ml.MlModelRegistry.DEFAULT_IDLE_TIMEOUT_MS,
            idleScope = get(APP_SCOPE),
            register = true,
        ) { PapageiEmbedder.fromAssets(androidContext()) }
        val papageiEmbedder = com.heartline.shared.bp.PpgEmbedder { ppg, fs, features ->
            papagei.get()?.embed(ppg, fs, features)
        }
        BpRefiner(get(), get(), embedders = { listOf(MorphologyEmbedder, papageiEmbedder) })
    }
    single {
        val heart = get<HeartRepository>()
        val dispatcher = get<com.heartline.phone.notify.AlertDispatcher>()
        val context = androidContext()
        RecordIngestionCoordinator(
            records = get(),
            bpRefiner = get(),
            secondOpinion = get(),
            profiles = get(),
            onBpSafety = { id, atMs, reading ->
                if (heart.pressureAlert(id, atMs, reading)) dispatcher.dispatch("bp-$id")
            },
            scope = get(APP_SCOPE),
            enqueueEnrichment = { id, safety -> com.heartline.phone.sync.RecordEnrichmentWorker.enqueue(context, id, safety) },
            onRecordSynced = { id ->
                if (get<com.heartline.phone.healthconnect.HealthConnectSyncManager>().shouldSync()) {
                    com.heartline.phone.healthconnect.HealthConnectSyncWorker.enqueueRecord(context, id)
                }
            },
        )
    }
    single { PhoneStatusPublisher(get(), get(), get(), get()) }
    single { RemoteOpener(androidContext(), get()) }
    single { WatchOpener(get(), get(), get()) }
    single { com.heartline.phone.measure.WatchFeatures(androidContext()) }
    single {
        val records = get<RecordRepository>()
        val transport = get<DataLayerTransport>()
        val features = get<com.heartline.phone.measure.WatchFeatures>()
        val bp = get<BpRepository>()
        val sender = get<PhoneSyncSender>()
        val opener = get<RemoteOpener>()
        val lastNodeId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        com.heartline.phone.measure.MeasureSessionManager(
            probe = {
                val (status, nodeId) = transport.probePeer()
                lastNodeId.set(nodeId)
                status
            },
            features = features::get,
            calibrated = { bp.calibration.first()?.isValid(System.currentTimeMillis()) == true },
            open = { route ->
                val stamped = com.heartline.shared.nav.EntryLinks.stamp(route, System.currentTimeMillis())
                opener.open(com.heartline.datalayer.DeepLinks.watch(stamped), nodeId = lastNodeId.get())
            },
            cancelOnWatch = sender::cancelMeasure,
            recordSince = { metric, since ->
                val kind = com.heartline.shared.model.RecordKind.entries.firstOrNull { it.metric == metric }
                kind?.let { k -> records.latestSince(k, since)?.let { it.id to it.summary } }
            },
            scope = get(APP_SCOPE),
            openFast = sender::openOnWatch,
        )
    }
    single {
        val updates = get<UpdateRepository>()
        val features = get<com.heartline.phone.measure.WatchFeatures>()
        val settings = get<SettingsRepository>()
        val statusPublisher = get<PhoneStatusPublisher>()
        val bp = get<BpRepository>()
        val profiles = get<ProfileRepository>()
        val sender = get<PhoneSyncSender>()
        val notifier = get<PhoneNotifier>()
        val heart = get<HeartRepository>()
        val erasures = get<ErasureQueue>()
        val privacy = get<PrivacyManager>()
        val remoteLogs = get<RemoteLogs>()
        val inbox = get<WatchLogInbox>()
        val measure = get<com.heartline.phone.measure.MeasureSessionManager>()
        val sleepEvaluator = get<com.heartline.phone.sleep.SleepMlEvaluator>()
        PhoneSyncEngine(
            get(),
            get<RecordIngestionCoordinator>(),
            get<HeartIngestionCoordinator>(),
            erasures = erasures,
            onEraseAck = erasures::acknowledge,
            onDeleteRecord = privacy::deleteRecord,
            onHello = { hello ->
                erasures.retry()
                // The watch says hello on start and on every link check: reply with everything it gates on.
                HLog.i("Heartline/Link", "hello from watch: ${hello.describe()}")
                updates.setWatchVersion(hello.appVersion)
                features.set(hello.features)
                // Settings changed on the watch while the phone was away may be newer than ours.
                hello.settings?.let {
                    if (settings.applyRemote(it)) Reminders.sync(androidContext(), settings.current())
                }
                sender.sendStatus(statusPublisher.current())
                sender.sendSettings(settings.current())
                bp.resendCalibration(orNull = true)
                profiles.resend()
                sleepEvaluator.latestStagedSummary()?.let { sender.sendSleepSummary(it) }
            },
            onAlertRead = { id -> heart.markAlertRead(id) > 0 },
            onCaptureResult = bp::onCaptureResult,
            onSetupRequest = { notifier.setupRequest(it.target) },
            onSettings = { incoming ->
                if (settings.applyRemote(incoming, echo = true)) {
                    val applied = settings.current()
                    HLog.i("Heartline/Settings", "changed on watch: ${applied.describe()}")
                    Reminders.sync(androidContext(), applied)
                    if (applied != incoming) sender.sendSettings(applied)
                }
            },
            // Raw blood-pressure session logs (every sensor), kept for the export.
            onSessionLog = { id, bytes ->
                if (!erasures.removed(id)) bp.saveSession(id, bytes, erasures.throughMs)
            },
            onLogs = remoteLogs::onLogs,
            onLogSegment = remoteLogs::onSegment,
            onArchive = inbox::receive,
            onMeasureState = measure::onState,
            onMeasureResult = measure::onResult,
            onError = { path, error -> HLog.w("Heartline/Sync", "could not handle $path", error) },
            sender = sender,
        )
    }
    factory {
        val ctx = androidContext()
        RecordFormatter(
            ctx.getString(R.string.date_today),
            ctx.getString(R.string.date_yesterday),
            ctx.getString(R.string.home_bp_calibration_left).replace("%1\$d", "%d"),
            ctx.getString(R.string.bp_needs_calibration),
            ctx.getString(R.string.vitals_background_title),
        )
    }
    viewModel { HomeViewModel(get(), get(), get(), get(), get(), get(), get(), BuildConfig.VERSION_NAME) }
    viewModel { com.heartline.phone.ui.sleep.SleepViewModel(get(), get(), get()) }
    viewModel { EcgListViewModel(get(), get()) }
    single { EcgReportBuilder(androidContext()) }
    single { com.heartline.phone.report.PosturalReportBuilder(androidContext(), BuildConfig.VERSION_NAME) }
    viewModel { params -> EcgDetailViewModel(params.get(), get(), get(), get(), get()) }
    viewModel {
        val ctx = androidContext()
        SettingsViewModel(
            repository = get(),
            heart = get(),
            privacy = get(),
            settings = get(),
            sync = get(),
            exporter = get(),
            quickTileMetricFlow = com.heartline.phone.qs.QuickTilePrefs.metric(ctx),
            onQuickTileMetric = { com.heartline.phone.qs.QuickTilePrefs.setMetric(ctx, it) },
            watchFeatures = get(),
            updates = get(),
        ) { Reminders.sync(ctx, it) }
    }
    viewModel {
        HeartRateViewModel(
            get(),
            get(),
            profile = get<ProfileRepository>().profile.map { it?.age() to it?.calcSex },
            settings = get<SettingsRepository>().monitor,
            watchLimits = get<SettingsRepository>().heartLimits,
            checks = get<RecordRepository>().observe(com.heartline.shared.model.RecordKind.HEART_RATE).map { list ->
                list.mapNotNull { r -> (r.summary as? com.heartline.shared.model.RecordSummary.HeartRate)?.let { r.startedAtMs to it } }
            },
        )
    }
    viewModel {
        com.heartline.phone.ui.heart.PosturalViewModel(
            get(),
            get(),
            age = get<ProfileRepository>().profile.map { it?.age() },
            reports = get(),
        )
    }
    viewModel { UpdatesViewModel(get(), get(), BuildConfig.VERSION_NAME, WorkManagerDownloads(androidContext()), get<PhoneNotifier>()::cancelUpdateReady) }
    viewModel { WhatsNewViewModel(get(), BuildConfig.VERSION_NAME) { BundledDoc.CHANGELOG.read(androidContext()) } }
    viewModel { MeasureViewModel(get(), get(), get()) }
    viewModel { DiagnosticsViewModel(get(), get(), get()) }
    viewModel { BpHomeViewModel(get(), get(), get(), exportsDir = java.io.File(androidContext().cacheDir, "exports")) }
    viewModel {
        val opener = get<WatchOpener>()
        CalibrationViewModel(get(), openOnWatch = opener::open, measure = get())
    }
    viewModel { params ->
        val settings = get<SettingsRepository>()
        MetricDetailViewModel(
            params.get(),
            get(),
            get(),
            get(),
            settings.vitalsLimits,
            settings.stressLimits,
            settings.monitor.map { it.spo2Interval },
            temperatureFahrenheit = settings.monitor.map { it.temperatureFahrenheit },
        )
    }
    viewModel { BodyCompositionViewModel(get(), get(), get()) }
    viewModel { ProfileViewModel(get()) }
    viewModel { OpenOnWatchViewModel(get()) }
    viewModel { WatchLinkViewModel(get(), get()) }
    viewModel { com.heartline.phone.ui.share.ShareViewModel(get(), get()) }
    viewModel { OnboardingViewModel(get()) }
    viewModel { com.heartline.phone.ui.onboarding.MonitoringSetupViewModel(get(), get()) { Reminders.sync(androidContext(), it) } }
    viewModel { com.heartline.phone.ui.emergency.EmergencyViewModel(get()) }
    single { DataExporter(androidContext()) }
    single { com.heartline.phone.widget.WidgetDataSource(get(), get(), get(), { get() }, profiles = get(), settings = get()) }
    single { com.heartline.phone.widget.WidgetUpdater(androidContext(), get(), get(), get(), get(), get()) { HeartlineQsTile.refreshAll(androidContext()) } }
    viewModel {
        AlertsViewModel(
            get(),
            get(),
            get<RecordRepository>().observe(RecordKind.ECG).map { list ->
                list.mapNotNull { r -> (r.summary as? RecordSummary.Ecg)?.result?.let { r.startedAtMs to it } }
            },
        )
    }
    viewModel { com.heartline.phone.ui.history.TodayViewModel(get(), get()) }
    viewModel { com.heartline.phone.ui.history.HistoryViewModel(get(), get(), get(), get(), get()) }
    viewModel { com.heartline.phone.ui.history.ReportsViewModel(get(), get(), get(), get(), get(), get(), get()) }
    viewModel { com.heartline.phone.ui.history.RecordViewModel(get(), get(), get()) }
    viewModel { com.heartline.phone.ui.history.AppShellViewModel(get(), get(), get(), get(), get()) }
    single { com.heartline.phone.healthconnect.HealthConnectPrefs(androidContext()) }
    single<com.heartline.phone.healthconnect.HealthConnectGateway> {
        com.heartline.phone.healthconnect.AndroidHealthConnectGateway(androidContext())
    }
    single {
        com.heartline.phone.healthconnect.HealthConnectSyncManager(
            context = androidContext(),
            gateway = get(),
            prefs = get(),
            records = get(),
            heart = get(),
            settings = get(),
            profiles = get(),
        )
    }
    viewModel { com.heartline.phone.ui.settings.HealthConnectViewModel(get()) }
}
