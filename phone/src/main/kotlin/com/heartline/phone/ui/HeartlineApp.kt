// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.heartline.bubbles.icons.History
import com.heartline.bubbles.icons.Insights
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.format.label
import com.heartline.phone.link.OpenResult
import com.heartline.phone.nav.PhoneNav
import com.heartline.phone.nav.PhoneRoutes
import com.heartline.phone.nav.WatchRoutes
import com.heartline.phone.qs.BpQsTile
import com.heartline.phone.qs.EcgQsTile
import com.heartline.phone.qs.HeartlineQsTile
import com.heartline.phone.share.AiShare
import com.heartline.phone.share.AiTarget
import com.heartline.phone.share.ResultSummary
import com.heartline.phone.ui.body.BodyCompositionScreen
import com.heartline.phone.ui.body.BodyCompositionViewModel
import com.heartline.phone.ui.bp.BpCalibrationScreen
import com.heartline.phone.ui.bp.BpHomeScreen
import com.heartline.phone.ui.bp.BpHomeViewModel
import com.heartline.phone.ui.bp.CalibrationViewModel
import com.heartline.phone.ui.components.LocalOpenAppHome
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.diagnostics.DiagnosticsQuestion
import com.heartline.phone.ui.diagnostics.DiagnosticsScreen
import com.heartline.phone.ui.diagnostics.DiagnosticsViewModel
import com.heartline.phone.ui.diagnostics.rememberLogFolderPicker
import com.heartline.phone.ui.ecg.DeleteRecordingDialog
import com.heartline.phone.ui.ecg.EcgDetailScreen
import com.heartline.phone.ui.ecg.EcgDetailViewModel
import com.heartline.phone.ui.ecg.EcgHomeScreen
import com.heartline.phone.ui.ecg.EcgListViewModel
import com.heartline.phone.ui.ecg.EcgRecordUi
import com.heartline.phone.ui.ecg.SymptomsSheetContent
import com.heartline.phone.ui.emergency.labelRes
import com.heartline.phone.ui.heart.AlertDetails
import com.heartline.phone.ui.heart.AlertsViewModel
import com.heartline.phone.ui.heart.HeartRateScreen
import com.heartline.phone.ui.heart.HeartRateViewModel
import com.heartline.phone.ui.heart.PosturalReportScreen
import com.heartline.phone.ui.heart.PosturalViewModel
import com.heartline.phone.ui.heart.RiseDetailScreen
import com.heartline.phone.ui.heart.metric
import com.heartline.phone.ui.history.AppShellViewModel
import com.heartline.phone.ui.history.GuidancePrefs
import com.heartline.phone.ui.history.HistoryRoute
import com.heartline.phone.ui.history.LocalGuidancePrefs
import com.heartline.phone.ui.history.RecordRoute
import com.heartline.phone.ui.history.ReportsRoute
import com.heartline.phone.ui.history.details
import com.heartline.phone.ui.history.displayValue
import com.heartline.phone.ui.home.HomeScreen
import com.heartline.phone.ui.home.HomeViewModel
import com.heartline.phone.ui.legal.BundledDoc
import com.heartline.phone.ui.legal.LegalDocumentScreen
import com.heartline.phone.ui.measure.MeasureActions
import com.heartline.phone.ui.measure.MeasureScreen
import com.heartline.phone.ui.measure.MeasureViewModel
import com.heartline.phone.ui.metric.MetricDetailScreen
import com.heartline.phone.ui.metric.MetricDetailViewModel
import com.heartline.phone.ui.onboarding.MonitoringSetupRoute
import com.heartline.phone.ui.profile.ProfileScreen
import com.heartline.phone.ui.profile.ProfileViewModel
import com.heartline.phone.ui.settings.AboutScreen
import com.heartline.phone.ui.settings.DevModeHelpScreen
import com.heartline.phone.ui.settings.SettingsScreen
import com.heartline.phone.ui.settings.SettingsViewModel
import com.heartline.phone.ui.share.LocalAssistants
import com.heartline.phone.ui.share.LocalPdfAssistants
import com.heartline.phone.ui.share.LocalSending
import com.heartline.phone.ui.share.ShareFormat
import com.heartline.phone.ui.share.ShareRequest
import com.heartline.phone.ui.share.ShareViewModel
import com.heartline.phone.ui.share.rememberShareSheet
import com.heartline.phone.ui.sleep.SleepScreen
import com.heartline.phone.ui.sleep.SleepViewModel
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.phone.ui.update.UpdatesScreen
import com.heartline.phone.ui.update.UpdatesViewModel
import com.heartline.phone.ui.update.WhatsNewAfterUpdate
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.model.Metric
import com.heartline.shared.nav.EntryLinks
import com.heartline.shared.sync.PeerProbe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.io.IOException
import java.time.ZoneId

object Routes {
    const val HOME = "home"
    const val HISTORY = "history"
    const val REPORTS = "reports"
    const val WEEK = "reports/{day}"
    const val HISTORY_FOR = "history/{kind}"
    const val REPORT_FOR = "report/{kind}"
    const val RECORD = "record/{id}"
    const val ALERT = "alerts/{id}"
    const val SETTINGS = "settings"
    const val NOTIFICATIONS = "settings/notifications"
    const val HEALTH_CONNECT = "settings/health_connect"
    const val MONITORING_SETUP = "monitoring_setup"
    const val ECG = "ecg"
    const val ECG_DETAIL = "ecg/{id}"
    const val HEART_RATE = "heart_rate"
    const val SLEEP = "sleep"
    const val ALERTS = "alerts"
    const val POSTURAL = PhoneNav.POSTURAL_ROUTE
    const val POSTURAL_RISE = "${PhoneNav.POSTURAL_ROUTE}/{start}"
    const val BLOOD_PRESSURE = "blood_pressure"
    const val BP_CALIBRATION = "blood_pressure/calibration"
    const val METRIC = "metric/{metric}"
    const val PROFILE = "profile"
    const val ABOUT = "about"
    const val DEV_MODE_HELP = "help/dev_mode"
    const val DOC = "doc/{doc}"
    const val UPDATES = PhoneNav.UPDATES_ROUTE
    const val DIAGNOSTICS = "diagnostics"

    /** A measurement run from the phone (the watch measures, this screen follows it). */
    const val MEASURE = "measure/{metric}"

    fun overview(metric: Metric) = when (metric) {
        Metric.ECG -> ECG
        Metric.HEART_RATE -> HEART_RATE
        Metric.BLOOD_PRESSURE -> BLOOD_PRESSURE
        else -> metric(metric)
    }

    fun measure(metric: Metric) = "measure/${metric.name}"

    fun doc(doc: BundledDoc) = "doc/${doc.route}"

    fun metric(metric: Metric) = "metric/${metric.name}"

    fun ecgDetail(id: String) = "ecg/$id"

    fun postural(start: Long) = "${PhoneNav.POSTURAL_ROUTE}/$start"

    fun sleep(dayEpoch: Long) = "$SLEEP?day=$dayEpoch"
}

private data class Tab(val route: String, val label: Int, val icon: ImageVector, val outline: ImageVector)

private val tabs = listOf(
    Tab(Routes.HOME, R.string.tab_home, Icons.Rounded.Home, Icons.Outlined.Home),
    Tab(Routes.HISTORY, R.string.tab_history, Icons.Rounded.History, Icons.Outlined.History),
    Tab(Routes.REPORTS, R.string.tab_reports, Icons.Rounded.Insights, Icons.Outlined.Insights),
    Tab(Routes.SETTINGS, R.string.tab_settings, Icons.Rounded.Settings, Icons.Outlined.Settings),
)

internal data class ResolvedPhoneLink(val target: String, val standalone: Boolean)

internal fun resolvePhoneDeepLink(raw: String, trusted: Boolean): ResolvedPhoneLink {
    val link = EntryLinks.parse(raw)
    val route = link.route
    val target = when {
        route == PhoneRoutes.PROFILE -> Routes.PROFILE
        route == PhoneRoutes.BP_CALIBRATION || route == Routes.BP_CALIBRATION -> Routes.BP_CALIBRATION
        route == PhoneRoutes.DEV_MODE_HELP || route == Routes.DEV_MODE_HELP -> Routes.DEV_MODE_HELP
        route == PhoneRoutes.SETTINGS -> Routes.SETTINGS
        route == Routes.UPDATES -> Routes.UPDATES
        route == PhoneNav.UPDATES_INSTALL_ROUTE -> if (trusted) route else Routes.UPDATES
        route in setOf(
            Routes.HEART_RATE,
            Routes.ECG,
            Routes.BLOOD_PRESSURE,
            Routes.SLEEP,
            Routes.POSTURAL,
            Routes.ALERTS,
            Routes.REPORTS,
            Routes.HISTORY,
        ) -> route
        route.matches(Regex("alerts/[a-zA-Z0-9._:-]{1,128}")) -> route
        route.matches(Regex("reports/[0-9]{1,7}")) -> route
        route.startsWith("metric/") && Metric.entries.any { route == Routes.metric(it) } ->
            Routes.overview(Metric.valueOf(route.substringAfter('/')))
        else -> {
            val measureMetric = Metric.entries.firstOrNull { it.measuresOnPhone && route == Routes.measure(it) }
            when {
                measureMetric == null -> Routes.HOME
                trusted -> route
                measureMetric == Metric.HEART_RATE -> Routes.HEART_RATE
                measureMetric == Metric.BLOOD_PRESSURE -> Routes.BLOOD_PRESSURE
                measureMetric == Metric.ECG -> Routes.ECG
                else -> Routes.metric(measureMetric)
            }
        }
    }
    return ResolvedPhoneLink(target = target, standalone = trusted && link.external)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HeartlineApp(
    navController: NavHostController = rememberNavController(),
    openAlerts: Boolean = false,
    onAlertsHandled: () -> Unit = {},
    deepLink: String? = null,
    trustedDeepLink: Boolean = false,
    onDeepLinkHandled: () -> Unit = {},
) {
    val shellVm: AppShellViewModel = koinViewModel()
    val snackbar = remember { SnackbarHostState() }
    val linkScope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(openAlerts) {
        if (openAlerts) {
            navController.navigate(Routes.ALERTS) { launchSingleTop = true }
            onAlertsHandled()
        }
    }
    LaunchedEffect(deepLink, trustedDeepLink) {
        val raw = deepLink ?: return@LaunchedEffect
        val resolved = resolvePhoneDeepLink(raw, trustedDeepLink)
        if (navController.currentDestination?.route in listOf(Routes.MEASURE, Routes.BP_CALIBRATION) && shellVm.activeMeasureSession) {
            onDeepLinkHandled()
            linkScope.launch { snackbar.showSnackbar(context.getString(R.string.dash_resume)) }
            return@LaunchedEffect
        }
        try {
            when {
                navController.currentDestination?.route == resolved.target -> Unit
                tabs.any { it.route == resolved.target } -> navController.navigateTab(resolved.target)
                // From a widget, Quick Settings or a notification the screen stands alone: Back returns
                // to wherever the user was (the home screen), not to the app's home.
                resolved.standalone && navController.currentDestination?.route == Routes.HOME -> navController.navigate(resolved.target) {
                    popUpTo(navController.graph.id) { inclusive = true }
                    launchSingleTop = true
                }
                else -> navController.navigate(resolved.target) { launchSingleTop = true }
            }
        } catch (_: IllegalArgumentException) {
            HLog.w("Heartline/Navigation", "Rejected incoming destination")
            linkScope.launch { snackbar.showSnackbar(context.getString(R.string.nav_open_failed)) }
        }
        onDeepLinkHandled()
    }
    // One opener for every "Measure on watch" button, with a snackbar saying what happened.
    val opener: OpenOnWatchViewModel = koinViewModel()
    LaunchedEffect(opener) {
        opener.events.collect { result ->
            val text = when (result) {
                OpenResult.OPENED -> R.string.open_result_opened
                OpenResult.NOTIFIED -> R.string.open_result_notified
                OpenResult.NO_WATCH -> R.string.open_result_no_watch
            }
            snackbar.showSnackbar(context.getString(text))
        }
    }
    val openOnWatch: (String) -> Unit = { opener.open(it) }
    val shareVm: ShareViewModel = koinViewModel()
    val sharing by shareVm.sharing.collectAsStateWithLifecycle()
    var assistants by remember { mutableStateOf(emptyList<AiTarget>()) }
    LifecycleResumeEffect(sharing.aiEnabled, sharing.attachPdf) {
        assistants = if (sharing.aiEnabled) AiShare.available(context) else emptyList()
        onPauseOrDispose {}
    }
    val share = rememberShareSheet(shareVm, assistants)
    val monitor by shellVm.monitor.collectAsStateWithLifecycle()
    val heartLimits by shellVm.heartLimits.collectAsStateWithLifecycle()
    val vitalsLimits by shellVm.vitalsLimits.collectAsStateWithLifecycle()
    val fahrenheit = monitor?.temperatureFahrenheit == true
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: Routes.HOME
    val activity = LocalActivity.current
    // A screen opened on its own (from a widget…) has nothing under it: Back leaves the app.
    val standalone = backStack != null && navController.previousBackStackEntry == null && tabs.none { it.route == route }
    val goBack: () -> Unit = {
        if (navController.currentBackStackEntry == backStack) {
            if (navController.previousBackStackEntry == null) activity?.finish() else navController.popBackStack()
        }
    }
    if (backStack != null && route == Routes.HOME && deepLink == null) {
        var checked by rememberSaveable { mutableStateOf(false) }
        if (!checked) {
            WhatsNewAfterUpdate(
                BuildConfig.VERSION_NAME,
                onAllNotes = { navController.navigate(Routes.doc(BundledDoc.CHANGELOG)) },
                onChecked = { checked = true },
            )
        } else {
            val diagnostics: DiagnosticsViewModel = koinViewModel()
            val diagnosticsUi by diagnostics.ui.collectAsStateWithLifecycle()
            var askedNow by rememberSaveable { mutableStateOf(false) }
            if (diagnosticsUi.shouldAsk && !askedNow) {
                DiagnosticsQuestion { keep ->
                    askedNow = true
                    diagnostics.setEnabled(keep)
                }
            }
        }
    }
    BackHandler(enabled = standalone) { activity?.finish() }
    val scope = rememberCoroutineScope()
    val openHome: () -> Unit = {
        navController.navigate(Routes.HOME) {
            popUpTo(navController.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }
    val historyFor: (Metric?) -> Unit = { metric ->
        if (metric == null) navController.navigateTab(Routes.HISTORY) else navController.navigate("history/${metric.name}")
    }
    val reportsFor: (Metric?) -> Unit = { metric ->
        if (metric == null) navController.navigateTab(Routes.REPORTS) else navController.navigate("report/${metric.name}")
    }
    val showRecord: (Metric, String) -> Unit = { metric, id ->
        navController.navigate(if (metric == Metric.ECG) Routes.ecgDetail(id) else "record/$id")
    }
    val measure: (Metric) -> Unit = { metric ->
        when (metric) {
            Metric.ECG -> openOnWatch(WatchRoutes.ECG)
            Metric.BODY_COMPOSITION -> openOnWatch(WatchRoutes.quick(metric))
            else -> navController.navigate(Routes.measure(metric))
        }
    }
    fun shareEcg(current: EcgRecordUi, ask: AiTarget? = null) {
        val summary = current.toSummary()
        share(
            ShareRequest(
                kind = "ECG",
                destination = ask,
                title = context.getString(R.string.metric_ecg),
                subtitle = "${summary.reportTime} · ${context.getString(current.result.label)}",
                formats = listOf(
                    ShareFormat("pdf", "application/pdf", R.string.share_format_pdf) { file, name, profile -> shellVm.exportEcgPdf(summary, profile, name, file) },
                    ShareFormat("png", "image/png", R.string.share_format_image) { file, name, profile -> shellVm.exportEcgImage(summary, profile, name, file) },
                ),
                text = { prompt, person -> ResultSummary.ecg(context.resources, summary, person, prompt) },
            ),
        )
    }
    Scaffold(
        containerColor = HeartlineTheme.colors.background,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (tabs.any { it.route == route }) OneUiBottomBar(route) { navController.navigateTab(it) } },
    ) { padding ->
        // Only the bottom is applied (screens draw under the status bar themselves); consume it so a
        // screen's imePadding doesn't add the navigation and bottom bars on top of the keyboard.
        val bottom = PaddingValues(bottom = padding.calculateBottomPadding())
        Box(Modifier.fillMaxSize().padding(bottom).consumeWindowInsets(bottom)) {
            CompositionLocalProvider(
                LocalAssistants provides assistants.filter { it.acceptsText },
                LocalPdfAssistants provides assistants.filter { sharing.attachPdf && it.acceptsPdf },
                LocalSending provides shareVm.request?.destination?.packageName,
                LocalGuidancePrefs provides GuidancePrefs(monitor, heartLimits, vitalsLimits),
                LocalOpenAppHome provides if (standalone) openHome else null,
            ) {
                val reduced = com.heartline.phone.ui.theme.LocalReduceMotion.current
                NavHost(
                    navController,
                    startDestination = Routes.HOME,
                    enterTransition = {
                        when {
                            reduced -> EnterTransition.None
                            tabs.any { it.route == targetState.destination.route } -> fadeIn(tween(160))
                            else -> slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(260)) { it / 4 } + fadeIn(tween(200))
                        }
                    },
                    exitTransition = { if (reduced) ExitTransition.None else fadeOut(tween(140)) },
                    popEnterTransition = { if (reduced) EnterTransition.None else fadeIn(tween(180)) },
                    popExitTransition = {
                        if (reduced) {
                            ExitTransition.None
                        } else {
                            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(220)) { it / 4 } + fadeOut(tween(180))
                        }
                    },
                ) {
                    composable(Routes.HOME) {
                        val vm: HomeViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        val linkVm: WatchLinkViewModel = koinViewModel()
                        val link by linkVm.link.collectAsStateWithLifecycle()
                        val emergencyVm: com.heartline.phone.ui.emergency.EmergencyViewModel = koinViewModel()
                        val emergencyShortcut by emergencyVm.shortcut.collectAsStateWithLifecycle()
                        LifecycleResumeEffect(Unit) {
                            linkVm.refresh()
                            onPauseOrDispose {}
                        }
                        HomeScreen(
                            state,
                            versionMismatch = state.versionMismatch,
                            updateReady = state.updateReady,
                            onUpdates = { navController.navigate(Routes.UPDATES) },
                            onInstallUpdate = { navController.navigate(PhoneNav.UPDATES_INSTALL_ROUTE) },
                            watchLink = link,
                            onWatchRetry = linkVm::refresh,
                            onOpenWatch = linkVm::openWatchApp,
                            onOpenEcg = { navController.navigate(Routes.ECG) },
                            onOpenSleep = { navController.navigate(Routes.SLEEP) },
                            onOpenMetric = { navController.navigate(Routes.overview(it)) },
                            onAlerts = { navController.navigate(Routes.ALERTS) },
                            emergency = if (emergencyShortcut) {
                                { context.startActivity(com.heartline.phone.emergency.EmergencyIntents.openHelp(context)) }
                            } else {
                                null
                            },
                            today = {
                                com.heartline.phone.ui.history.TodayCard(
                                    onMeasure = measure,
                                    onRecord = showRecord,
                                    onSetup = { navController.navigate(Routes.SETTINGS) },
                                )
                                Box(Modifier.padding(horizontal = 20.dp)) {
                                    com.heartline.phone.ui.emergency.AccessReview(afterUpdate = true)
                                }
                                com.heartline.phone.ui.emergency.ContactReminder()
                            },
                        )
                    }
                    listOf(Routes.HISTORY, Routes.HISTORY_FOR, Routes.ALERTS).forEach { path ->
                        composable(path) { entry ->
                            val metric = entry.arguments?.getString("kind")?.let { runCatching { Metric.valueOf(it) }.getOrNull() }
                            val alertsVm: AlertsViewModel = koinViewModel()
                            HistoryRoute(
                                onOpenRecord = showRecord,
                                onOpenSleep = { dayEpoch -> navController.navigate(Routes.sleep(dayEpoch)) },
                                onReports = reportsFor,
                                onOpenAlert = { navController.navigate("alerts/${Uri.encode(it)}") },
                                onMarkAllAlerts = { ids -> ids.forEach { alertsVm.markRead(it) } },
                                alertsOnly = path == Routes.ALERTS,
                                metric = metric,
                                onBack = goBack.takeIf { metric != null || path == Routes.ALERTS },
                            )
                        }
                    }
                    listOf(Routes.REPORTS, Routes.REPORT_FOR, Routes.WEEK).forEach { path ->
                        composable(path) { entry ->
                            ReportsRoute(
                                navigation = navController,
                                owner = entry,
                                share = share,
                                onHistory = historyFor,
                                onOpenSleep = { navController.navigate(Routes.SLEEP) },
                                onOpenPostural = { navController.navigate(Routes.POSTURAL) },
                                metric = entry.arguments?.getString("kind")?.let { runCatching { Metric.valueOf(it) }.getOrNull() },
                                weekEnd = entry.arguments?.getString("day")?.toLongOrNull(),
                                onBack = goBack.takeUnless { path == Routes.REPORTS },
                            )
                        }
                    }
                    composable(Routes.RECORD) { entry ->
                        val fromHistory = navController.previousBackStackEntry?.destination?.route in listOf(Routes.HISTORY, Routes.HISTORY_FOR)
                        RecordRoute(
                            id = entry.arguments?.getString("id").orEmpty(),
                            onBack = goBack,
                            share = share,
                            onRepeat = measure,
                            onViewHistory = if (fromHistory) null else historyFor,
                            onDelete = { id ->
                                scope.launch {
                                    try {
                                        shellVm.requestDelete(id)
                                        if (navController.currentBackStackEntry == entry) goBack()
                                    } catch (_: IOException) {
                                        snackbar.showSnackbar(context.getString(R.string.dash_unavailable))
                                    }
                                }
                            },
                        )
                    }
                    composable(Routes.ALERT) { entry ->
                        val id = entry.arguments?.getString("id")
                        val vm: AlertsViewModel = koinViewModel()
                        val alerts by vm.alerts.collectAsStateWithLifecycle()
                        val alert = alerts.firstOrNull { it.id == id }
                        if (alert == null) {
                            MissingRecord(goBack)
                        } else {
                            LaunchedEffect(alert.id) { vm.markRead(alert.id) }
                            AlertDetails(
                                alert = alert,
                                fahrenheit = fahrenheit,
                                onBack = goBack,
                                onReview = {
                                    val record = alert.event?.bpRecordId
                                    when {
                                        record != null -> showRecord(Metric.BLOOD_PRESSURE, record)
                                        alert.trend == HeartTrend.POSTURAL_RISE -> navController.navigate(Routes.POSTURAL)
                                        else -> navController.navigate(Routes.overview(alert.metric))
                                    }
                                },
                                onWatch = openOnWatch,
                                onHeart = { navController.navigate(Routes.HEART_RATE) },
                            )
                        }
                    }
                    listOf(Routes.SETTINGS, Routes.NOTIFICATIONS).forEach { page ->
                        composable(page) {
                            val vm: SettingsViewModel = koinViewModel()
                            val ctx = LocalContext.current
                            val settingsMonitor by vm.monitor.collectAsStateWithLifecycle()
                            val confirmed by vm.confirmedRevision.collectAsStateWithLifecycle()
                            val features by vm.watchFeaturesAdvertised.collectAsStateWithLifecycle()
                            val hLimits by vm.heartLimits.collectAsStateWithLifecycle()
                            val vLimits by vm.vitalsLimits.collectAsStateWithLifecycle()
                            val sLimits by vm.stressLimits.collectAsStateWithLifecycle()
                            val sharingPrefs by vm.sharing.collectAsStateWithLifecycle()
                            val quickTileMetric by vm.quickTileMetric.collectAsStateWithLifecycle()
                            val privacyPending by vm.privacyPending.collectAsStateWithLifecycle()
                            val privacyState by vm.privacyState.collectAsStateWithLifecycle()
                            val watchVersion by vm.watchVersion.collectAsStateWithLifecycle()
                            val linkVm: WatchLinkViewModel = koinViewModel()
                            val link by linkVm.link.collectAsStateWithLifecycle()
                            val emergencyVm: com.heartline.phone.ui.emergency.EmergencyViewModel = koinViewModel()
                            val readiness by emergencyVm.readiness.collectAsStateWithLifecycle()
                            val hcVm: com.heartline.phone.ui.settings.HealthConnectViewModel = koinViewModel()
                            val hcStatus by hcVm.status.collectAsStateWithLifecycle()
                            LaunchedEffect(vm) {
                                vm.saveFailed.collect {
                                    snackbar.showSnackbar(ctx.getString(R.string.setup_save_error))
                                }
                            }
                            LifecycleResumeEffect(Unit) {
                                linkVm.refresh()
                                emergencyVm.refresh()
                                hcVm.refresh()
                                onPauseOrDispose {}
                            }
                            val connected = link?.probe == PeerProbe.REACHABLE
                            val synced = confirmed == settingsMonitor.updatedAtMs
                            val needsPermission = connected && settingsMonitor.passiveHeartRate &&
                                features?.contains(com.heartline.shared.sync.Features.MONITOR_PERMISSION_REQUIRED) == true
                            var attempt by remember { mutableStateOf(0) }
                            val openingRevision = remember { settingsMonitor.updatedAtMs }
                            var sending by remember { mutableStateOf(false) }
                            LaunchedEffect(connected, attempt, synced, settingsMonitor.updatedAtMs) {
                                sending = connected && !synced
                                if (sending) {
                                    kotlinx.coroutines.withTimeoutOrNull(5_000) {
                                        if (attempt > 0 || settingsMonitor.updatedAtMs == openingRevision) vm.retrySync()
                                        delay(2_500)
                                    }
                                    sending = false
                                }
                            }
                            val syncLabel = stringResource(
                                when {
                                    link == null -> R.string.settings_sync_phone_only
                                    !connected -> R.string.settings_sync_waiting
                                    needsPermission -> R.string.settings_sync_permission_needed
                                    features?.contains(com.heartline.shared.sync.Features.MONITOR_ACK) == false -> R.string.settings_sync_ack_unavailable
                                    synced -> R.string.settings_sync_synced
                                    sending -> R.string.settings_sync_syncing
                                    else -> R.string.settings_sync_retry
                                },
                            )
                            SettingsScreen(
                                settingsMonitor,
                                versionName = BuildConfig.VERSION_NAME,
                                watchLink = link,
                                onOpenWatch = { openOnWatch("") },
                                onDevModeHelp = { navController.navigate(Routes.DEV_MODE_HELP) },
                                onOpenAlerts = { navController.navigate(Routes.ALERTS) },
                                initialPage = if (page == Routes.NOTIFICATIONS) {
                                    com.heartline.phone.ui.settings.SettingsPage.NOTIFICATIONS
                                } else {
                                    com.heartline.phone.ui.settings.SettingsPage.MAIN
                                },
                                emergencyStatus = stringResource(readiness.labelRes()),
                                healthConnectSubtitle = com.heartline.phone.ui.settings.healthConnectSummary(hcStatus),
                                onHealthConnect = { navController.navigate(Routes.HEALTH_CONNECT) },
                                syncLabel = syncLabel,
                                retrySync = when {
                                    needsPermission -> ({ openOnWatch("") })
                                    sending || synced || !connected -> null
                                    else -> ({ attempt++ })
                                },
                                onExitPage = goBack.takeIf { page == Routes.NOTIFICATIONS },
                                watchConnected = link?.let { it.probe == PeerProbe.REACHABLE },
                                onChange = vm::change,
                                onDeleteAll = { vm.deleteAll() },
                                onResetAll = vm::resetAll,
                                onRetryErasure = vm::retryErasure,
                                privacyPending = privacyPending,
                                privacyState = privacyState,
                                onProfile = { navController.navigate(Routes.PROFILE) },
                                onWatch = linkVm::refresh,
                                onTestLink = linkVm::diagnose,
                                watchVersion = watchVersion,
                                onExport = {
                                    share(
                                        ShareRequest(
                                            kind = "Export",
                                            title = ctx.getString(R.string.share_title),
                                            formats = listOf(ShareFormat("csv", "text/csv", R.string.share_format_csv) { name, _, _ -> vm.exportFile(name) }),
                                            text = { _, _ -> "" },
                                            allowAi = false,
                                        ),
                                    )
                                },
                                onAbout = { navController.navigate(Routes.ABOUT) },
                                onUpdates = { navController.navigate(Routes.UPDATES) },
                                onDiagnostics = { navController.navigate(Routes.DIAGNOSTICS) },
                                diagnosticLogs = settingsMonitor.diagnosticLogs,
                                sharing = sharingPrefs,
                                onAiPrompt = vm::setAiPrompt,
                                onAiEnabled = vm::setAiEnabled,
                                onAiLanguage = vm::setAiLanguage,
                                onAiAttachPdf = vm::setAiAttachPdf,
                                onReportName = vm::setReportName,
                                quickTileMetric = quickTileMetric,
                                onQuickTileMetric = vm::setQuickTileMetric,
                                heartLimits = hLimits,
                                vitalsLimits = vLimits,
                                stressLimits = sLimits,
                                onHealthAnswers = { navController.navigate(Routes.MONITORING_SETUP) },
                                onAddQuickTiles = {
                                    val asked = addQuickTiles(ctx, HeartlineQsTile.ALL) { added ->
                                        if (added) scope.launch { snackbar.showSnackbar(ctx.getString(R.string.settings_quick_tiles_added)) }
                                    }
                                    if (!asked) scope.launch { snackbar.showSnackbar(ctx.getString(R.string.settings_quick_tiles_manual)) }
                                },
                            )
                        }
                    }
                    composable(Routes.MONITORING_SETUP) {
                        MonitoringSetupRoute(onDone = goBack, onBack = goBack, editing = true)
                    }
                    composable(Routes.ECG) {
                        val vm: EcgListViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        EcgHomeScreen(
                            state,
                            onRecordOnWatch = { openOnWatch(WatchRoutes.ECG) },
                            onBack = goBack,
                            onOpenRecord = { navController.navigate(Routes.ecgDetail(it)) },
                            onShareLatest = state.latest?.let { latest -> { shareEcg(latest) } },
                            onViewAll = { historyFor(Metric.ECG) },
                        )
                    }
                    composable(Routes.HEART_RATE) {
                        val vm: HeartRateViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        HeartRateScreen(
                            state,
                            onBack = goBack,
                            onOpenPostural = { navController.navigate(Routes.POSTURAL) },
                            onMeasureOnWatch = { navController.navigate(Routes.measure(Metric.HEART_RATE)) },
                            onHistory = { historyFor(Metric.HEART_RATE) },
                            onShare = { periodDays, activity ->
                                share(
                                    ShareRequest(
                                        "HeartRate",
                                        title = context.getString(R.string.metric_hr),
                                        metric = Metric.HEART_RATE,
                                        text = { prompt, person ->
                                            ResultSummary.heartRate(context.resources, state.toShareSummary(), person, prompt, periodDays, activity)
                                        },
                                    ),
                                )
                            },
                        )
                    }
                    composable(
                        "${Routes.SLEEP}?day={day}",
                        arguments = listOf(
                            navArgument("day") {
                                type = NavType.LongType
                                defaultValue = -1L
                            },
                        ),
                    ) { entry ->
                        val vm: SleepViewModel = koinViewModel()
                        val requestedDay = entry.arguments?.getLong("day") ?: -1L
                        LaunchedEffect(requestedDay) {
                            if (requestedDay >= 0L) vm.selectDay(requestedDay)
                        }
                        val state by vm.state.collectAsStateWithLifecycle()
                        SleepScreen(
                            state,
                            onSelectDay = vm::selectDay,
                            onBack = goBack,
                            onShare = state.shareSummary?.let { summary ->
                                {
                                    share(
                                        ShareRequest(
                                            "Sleep",
                                            title = context.getString(R.string.sleep_title),
                                            text = { prompt, person ->
                                                ResultSummary.sleep(context.resources, summary, person, prompt)
                                            },
                                        ),
                                    )
                                }
                            },
                        )
                    }
                    composable(Routes.BLOOD_PRESSURE) {
                        val vm: BpHomeViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        BpHomeScreen(
                            state,
                            onBack = goBack,
                            onCalibrate = { navController.navigate(Routes.BP_CALIBRATION) },
                            onMeasureOnWatch = { navController.navigate(Routes.measure(Metric.BLOOD_PRESSURE)) },
                            onValidate = vm::validateLatest,
                            onProfileChange = vm::saveProfile,
                            onHistory = { historyFor(Metric.BLOOD_PRESSURE) },
                            onReading = { showRecord(Metric.BLOOD_PRESSURE, it) },
                            onShare = {
                                share(
                                    ShareRequest(
                                        "BloodPressure",
                                        title = context.getString(R.string.metric_bp),
                                        metric = Metric.BLOOD_PRESSURE,
                                        subtitle = context.getString(R.string.review_bp_scope, state.readings.take(14).size, ZoneId.systemDefault().id),
                                        // Raw pulse waves with their cuff readings, for offline analysis (tools/ml/bp-ml).
                                        formats = listOf(
                                            ShareFormat("json", "application/json", R.string.share_format_bp_data) { name, _, _ ->
                                                vm.exportDataset(name)
                                            },
                                            // Every sensor of every session, for developing the algorithm (tools/ml/bp-ml/read_session.py).
                                            ShareFormat("zip", "application/zip", R.string.share_format_bp_sessions) { name, _, _ ->
                                                vm.exportSessions(name)
                                            },
                                        ),
                                        text = { prompt, person -> ResultSummary.bp(context.resources, state.toShareSummary(), person, prompt) },
                                    ),
                                )
                            },
                        )
                    }
                    composable(Routes.BP_CALIBRATION) {
                        val vm: CalibrationViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        BpCalibrationScreen(
                            state,
                            onBack = goBack,
                            onStart = { vm.startRound() },
                            onSubmit = { s, d, p -> vm.submitCuff(s, d, p) },
                            onDone = goBack,
                            onProfileChange = vm::setProfile,
                            onAddStanding = { vm.addStandingRound() },
                            onFinish = { vm.finish() },
                            onRetryRound = { vm.retryRound() },
                            onOpenRoundOnWatch = { vm.openRoundOnWatch() },
                        )
                    }
                    composable(Routes.METRIC) { entry ->
                        val metric = entry.arguments?.getString("metric")?.let { name -> Metric.entries.firstOrNull { it.name == name } } ?: Metric.SPO2
                        if (metric == Metric.BODY_COMPOSITION) {
                            val vm: BodyCompositionViewModel = koinViewModel()
                            val state by vm.state.collectAsStateWithLifecycle()
                            BodyCompositionScreen(
                                state,
                                onBack = goBack,
                                onHistory = { historyFor(metric) },
                                onReports = { reportsFor(metric) },
                                onMeasureOnWatch = { openOnWatch(WatchRoutes.quick(metric)) },
                                onShare = share,
                            )
                        } else {
                            val vm: MetricDetailViewModel = koinViewModel(key = metric.name) { parametersOf(metric) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            MetricDetailScreen(
                                state,
                                onBack = goBack,
                                onHistory = { historyFor(metric) },
                                onReports = { reportsFor(metric) },
                                onMeasureOnWatch = { navController.navigate(Routes.measure(metric)) },
                                onShare = share,
                            )
                        }
                    }
                    composable(Routes.MEASURE) { entry ->
                        val metric = entry.arguments?.getString("metric")?.let { name -> Metric.entries.firstOrNull { it.name == name } }
                            ?.takeIf { it.measuresOnPhone } ?: Metric.HEART_RATE
                        val vm: MeasureViewModel = koinViewModel()
                        val ui by vm.state.collectAsStateWithLifecycle()
                        val isFahrenheit by vm.fahrenheit.collectAsStateWithLifecycle()
                        val current = ui?.takeIf { it.metric == metric }
                        val recordId = current?.recordId
                        val syncedPair by remember(vm, recordId) { vm.syncedSummary(recordId) }
                            .collectAsStateWithLifecycle(false to null)
                        val isSynced = syncedPair.first
                        val shownSummary = syncedPair.second ?: current?.summary
                        val shareResult: (AiTarget?) -> Unit = { target ->
                            shownSummary?.let { summary ->
                                val lines = listOf(
                                    summary.displayValue(context.resources, isFahrenheit),
                                ) + summary.details(context.resources, isFahrenheit)
                                share(
                                    com.heartline.phone.ui.history.summaryRequest(
                                        context,
                                        metric.name,
                                        context.getString(metric.label),
                                        (lines + context.getString(R.string.not_a_diagnosis)).joinToString("\n"),
                                    ).copy(destination = target, readingText = lines.joinToString("\n")),
                                )
                            }
                        }
                        // Starts once per visit (not again after rotation); a session already running for it continues.
                        var started by rememberSaveable { mutableStateOf(false) }
                        LaunchedEffect(Unit) {
                            if (!started) {
                                started = true
                                vm.start(metric)
                            }
                        }
                        val hostActivity = LocalContext.current as? android.app.Activity
                        DisposableEffect(Unit) {
                            onDispose { if (hostActivity?.isChangingConfigurations != true) vm.dismiss() }
                        }
                        MeasureScreen(
                            current?.copy(summary = shownSummary),
                            metric,
                            MeasureActions(
                                onShare = if (shownSummary != null) ({ shareResult(null) }) else null,
                                onAsk = if (shownSummary != null) ({ shareResult(it) }) else null,
                                onCancel = vm::cancel,
                                onRetry = vm::retry,
                                onDone = goBack,
                                onOpenOnWatch = {
                                    openOnWatch(vm.watchRoute(metric))
                                    goBack()
                                },
                                onUpdates = { navController.navigate(Routes.UPDATES) },
                                onCalibrate = { navController.navigate(Routes.BP_CALIBRATION) { popUpTo(Routes.MEASURE) { inclusive = true } } },
                                onDevModeHelp = { navController.navigate(Routes.DEV_MODE_HELP) },
                                onProfile = { navController.navigate(Routes.PROFILE) },
                            ),
                            onBack = goBack,
                            fahrenheit = isFahrenheit,
                            synced = isSynced,
                        )
                    }
                    composable(Routes.PROFILE) {
                        val vm: ProfileViewModel = koinViewModel()
                        val profile by vm.profile.collectAsStateWithLifecycle()
                        ProfileScreen(profile, onBack = goBack, onSave = { vm.save(it) { goBack() } })
                    }
                    composable(Routes.DEV_MODE_HELP) {
                        DevModeHelpScreen(onBack = goBack, onCheckOnWatch = { openOnWatch(WatchRoutes.SETUP) })
                    }
                    composable(Routes.ABOUT) {
                        AboutScreen(BuildConfig.VERSION_NAME, onBack = goBack, onOpenDoc = { navController.navigate(Routes.doc(it)) })
                    }
                    // "updates?install=true" (the "ready to install" notification) starts the installer.
                    composable(
                        "${Routes.UPDATES}?install={install}",
                        arguments = listOf(
                            navArgument("install") {
                                type = NavType.BoolType
                                defaultValue = false
                            },
                        ),
                    ) { entry ->
                        val vm: UpdatesViewModel = koinViewModel()
                        val ui by vm.ui.collectAsStateWithLifecycle()
                        LaunchedEffect(vm) { vm.startActivity.collect { runCatching { context.startActivity(it) }.onFailure { vm.onPermissionUnavailable() } } }
                        LaunchedEffect(Unit) { vm.check() }
                        val installRequested = entry.arguments?.getBoolean("install") == true
                        var installAsked by rememberSaveable { mutableStateOf(false) }
                        LaunchedEffect(installRequested) {
                            if (installRequested && !installAsked) {
                                installAsked = true
                                vm.installReady()
                            }
                        }
                        LifecycleResumeEffect(vm) {
                            vm.onResume()
                            onPauseOrDispose {}
                        }
                        UpdatesScreen(
                            ui,
                            onBack = goBack,
                            onCheck = vm::check,
                            onInstall = vm::install,
                            onCancelDownload = vm::cancelDownload,
                            onAutoCheck = { vm.setAutoCheck(it) },
                            onTrack = { vm.setTrack(it) },
                        )
                    }
                    composable(Routes.DIAGNOSTICS) {
                        val vm: DiagnosticsViewModel = koinViewModel()
                        val ui by vm.ui.collectAsStateWithLifecycle()
                        val pickFolder = rememberLogFolderPicker(ui.folder) { vm.export(it) }
                        val pickLocal = rememberLogFolderPicker(ui.folder) { vm.export(it, phoneOnly = true) }
                        DiagnosticsScreen(
                            ui,
                            onBack = goBack,
                            onEnabled = { vm.setEnabled(it) },
                            onExport = pickFolder,
                            onLocalExport = pickLocal,
                            onDelete = { vm.delete() },
                        )
                    }
                    composable(Routes.HEALTH_CONNECT) {
                        val vm: com.heartline.phone.ui.settings.HealthConnectViewModel = koinViewModel()
                        val status by vm.status.collectAsStateWithLifecycle()
                        val permissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                            contract = androidx.health.connect.client.PermissionController.createRequestPermissionResultContract(),
                        ) { granted ->
                            vm.onPermissionsResult(granted)
                        }
                        LifecycleResumeEffect(vm) {
                            vm.refresh()
                            onPauseOrDispose {}
                        }
                        com.heartline.phone.ui.settings.HealthConnectScreen(
                            status = status,
                            onBack = goBack,
                            onToggleEnabled = { on ->
                                vm.setEnabled(on)
                                if (on && !status.hasAnyWritePermission) {
                                    if (status.needsSettingsRedirect) {
                                        runCatching { context.startActivity(vm.openHealthConnectSettingsIntent()) }.onFailure {
                                            android.widget.Toast.makeText(context, R.string.hc_open_error, android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    } else {
                                        scope.launch {
                                            val needed = vm.requestedPermissions()
                                            if (needed.isNotEmpty()) permissionLauncher.launch(needed)
                                        }
                                    }
                                }
                            },
                            onToggleImportProfile = { on ->
                                vm.setImportProfile(on)
                                if (on && status.enabled && !status.hasAllProfileReadPermissions) {
                                    if (status.needsSettingsRedirect) {
                                        runCatching { context.startActivity(vm.openHealthConnectSettingsIntent()) }.onFailure {
                                            android.widget.Toast.makeText(context, R.string.hc_open_error, android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    } else {
                                        scope.launch {
                                            val needed = vm.requestedPermissions(forceProfileRead = true)
                                            if (needed.isNotEmpty()) permissionLauncher.launch(needed)
                                        }
                                    }
                                }
                            },
                            onRequestPermissions = {
                                scope.launch {
                                    val needed = vm.requestedPermissions()
                                    if (needed.isNotEmpty()) permissionLauncher.launch(needed)
                                }
                            },
                            onOpenSettings = { context.startActivity(vm.openHealthConnectSettingsIntent()) },
                            onOpenStore = { context.startActivity(vm.openProviderStoreIntent()) },
                            onSyncNow = vm::syncNow,
                        )
                    }
                    composable(Routes.DOC) { entry ->
                        val doc = BundledDoc.fromRoute(entry.arguments?.getString("doc")) ?: BundledDoc.TERMS
                        LegalDocumentScreen(doc, onBack = goBack, onOpenDoc = { navController.navigate(Routes.doc(it)) })
                    }
                    composable(Routes.POSTURAL) {
                        val vm: PosturalViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        PosturalReportScreen(
                            state,
                            onBack = goBack,
                            onOpenRise = { navController.navigate(Routes.postural(it)) },
                            onShare = {
                                share(
                                    ShareRequest(
                                        kind = "AfterGettingUp",
                                        title = context.getString(R.string.postural_report_title),
                                        metric = Metric.HEART_RATE,
                                        subtitle = state.chartStart?.let { "$it – ${it.plusDays(29)}" }.orEmpty(),
                                        formats = listOf(
                                            ShareFormat("pdf", "application/pdf", R.string.share_format_pdf) { file, name, profile -> shellVm.exportPostural(state, profile, name, file) },
                                        ),
                                        text = { prompt, person -> ResultSummary.postural(context.resources, state, person, prompt) },
                                    ),
                                )
                            },
                        )
                    }
                    composable(Routes.POSTURAL_RISE) { entry ->
                        val start = entry.arguments?.getString("start")?.toLongOrNull()
                        val vm: PosturalViewModel = koinViewModel()
                        val state by vm.state.collectAsStateWithLifecycle()
                        val rise = state.rises.firstOrNull { it.startMs == start }
                        if (rise == null) {
                            MissingRecord(goBack)
                        } else {
                            RiseDetailScreen(
                                rise,
                                state.curves[rise.startMs].orEmpty(),
                                state.minRiseBpm,
                                onBack = goBack,
                                onSymptoms = { vm.setSymptoms(rise.startMs, it) },
                                onShare = {
                                    val summary = buildList {
                                        add("${rise.date} · ${rise.time}")
                                        add(context.getString(R.string.postural_rise_summary, rise.restBpm, rise.peakBpm))
                                        add(context.getString(R.string.postural_rise_row, rise.restBpm, rise.peakBpm, rise.riseBpm))
                                        if (rise.symptoms.isNotEmpty()) add(rise.symptoms.joinToString { context.getString(it.label) })
                                        add(context.getString(R.string.not_a_diagnosis))
                                    }
                                    share(
                                        com.heartline.phone.ui.history.summaryRequest(
                                            context,
                                            "AfterGettingUpRise",
                                            context.getString(R.string.postural_rise_title),
                                            summary.joinToString("\n"),
                                        ),
                                    )
                                },
                            )
                        }
                    }
                    composable(Routes.ECG_DETAIL) { entry ->
                        val id = entry.arguments?.getString("id").orEmpty()
                        val vm: EcgDetailViewModel = koinViewModel(key = id) { parametersOf(id) }
                        val record by vm.state.collectAsStateWithLifecycle()
                        var editing by rememberSaveable { mutableStateOf(false) }
                        var confirmDelete by remember { mutableStateOf(false) }
                        if (record == null) MissingRecord(goBack)
                        record?.let { current ->
                            EcgDetailScreen(
                                current,
                                onBack = goBack,
                                onShare = { shareEcg(current) },
                                onAsk = { target -> shareEcg(current, target) },
                                onHistory = { historyFor(Metric.ECG) },
                                onRepeat = { openOnWatch(WatchRoutes.ECG) },
                                onDelete = { confirmDelete = true },
                                onEditSymptoms = { editing = true },
                            )
                            if (editing) {
                                ModalBottomSheet(onDismissRequest = { editing = false }, containerColor = HeartlineTheme.colors.surface) {
                                    SymptomsSheetContent(current.symptoms) {
                                        vm.updateSymptoms(it)
                                        editing = false
                                    }
                                }
                            }
                            if (confirmDelete) {
                                DeleteRecordingDialog(
                                    onConfirm = {
                                        confirmDelete = false
                                        vm.delete { goBack() }
                                    },
                                    onDismiss = { confirmDelete = false },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MissingRecord(onBack: () -> Unit) {
    var waiting by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(750)
        waiting = false
    }
    ReachabilityScaffold(
        title = stringResource(if (waiting) R.string.dash_loading else R.string.dash_missing),
        onBack = onBack,
    ) {}
}

/** Offers each Quick Settings tile in turn (the system shows one dialog at a time). False when the phone can't ask. */
private fun addQuickTiles(context: Context, tiles: List<Class<out HeartlineQsTile>>, onResult: (Boolean) -> Unit): Boolean {
    val tile = tiles.firstOrNull() ?: return true
    val (label, icon) = when (tile) {
        EcgQsTile::class.java -> R.string.qs_name_ecg to R.drawable.ic_metric_ecg
        BpQsTile::class.java -> R.string.qs_name_bp to R.drawable.ic_metric_bp
        else -> R.string.qs_name_measure to R.drawable.ic_metric_spo2
    }
    return HeartlineQsTile.requestAdd(context, tile, context.getString(label), icon) { added ->
        onResult(added)
        addQuickTiles(context, tiles.drop(1), onResult)
    }
}

private fun NavHostController.navigateTab(route: String) = navigate(route) {
    popUpTo(graph.findStartDestination().id) { saveState = currentDestination?.route != Routes.SETTINGS }
    launchSingleTop = true
    restoreState = route != Routes.SETTINGS
}

@Composable
fun OneUiBottomBar(selectedRoute: String, onSelect: (String) -> Unit) {
    val colors = HeartlineTheme.colors
    NavigationBar(containerColor = colors.background, tonalElevation = Dp(0f)) {
        tabs.forEach { tab ->
            val selected = tab.route == selectedRoute
            NavigationBarItem(
                selected = selected,
                onClick = { onSelect(tab.route) },
                icon = { Icon(if (selected) tab.icon else tab.outline, contentDescription = null) },
                label = { Text(stringResource(tab.label), style = MaterialTheme.typography.labelMedium) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = colors.primary,
                    selectedTextColor = colors.primary,
                    unselectedIconColor = colors.onSurfaceVariant,
                    unselectedTextColor = colors.onSurfaceVariant,
                    indicatorColor = colors.surfaceVariant,
                ),
            )
        }
    }
}
