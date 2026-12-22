// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.onboarding

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.phone.R
import com.heartline.phone.emergency.EmergencyIntents
import com.heartline.phone.emergency.EmergencyReadiness
import com.heartline.phone.link.WatchLinkUi
import com.heartline.phone.ui.WatchLinkViewModel
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.components.WatchLinkCard
import com.heartline.phone.ui.emergency.EmergencyViewModel
import com.heartline.phone.ui.emergency.labelRes
import com.heartline.phone.ui.profile.ProfileScreen
import com.heartline.phone.ui.profile.ProfileViewModel
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.sync.PeerProbe
import org.koin.androidx.compose.koinViewModel

@Composable
fun Splash() {
    Box(Modifier.fillMaxSize().background(HeartlineTheme.colors.background), contentAlignment = Alignment.Center) {
        Illustration(Scene.BRAND, 192)
    }
}

@Composable
internal fun Story(
    scene: Scene,
    title: String,
    body: String,
    action: String,
    proceed: () -> Unit,
    skip: (() -> Unit)? = null,
    extra: @Composable () -> Unit = {},
) {
    val c = HeartlineTheme.colors
    Column(
        Modifier
            .fillMaxSize()
            .background(c.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
    ) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Illustration(scene)
            Text(
                title,
                style = MaterialTheme.typography.displaySmall,
                textAlign = TextAlign.Center,
                color = c.onBackground,
            )
            if (body.isNotEmpty()) {
                Text(
                    body,
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = c.onSurfaceVariant,
                )
            }
            extra()
        }
        Spacer(Modifier.height(12.dp))
        PillButton(action, proceed)
        if (skip != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(skip, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_maybe_later)) }
        }
    }
}

@Composable
fun OnboardingScreen(onGetStarted: () -> Unit = {}) {
    Story(
        Scene.DEVICES,
        stringResource(R.string.onboarding_title),
        stringResource(R.string.onboarding_body),
        stringResource(R.string.action_get_started),
        onGetStarted,
    )
}

@Composable
fun ConnectWatchScreen(
    link: WatchLinkUi?,
    onRetry: () -> Unit = {},
    onOpenWatch: () -> Unit = {},
    onContinue: () -> Unit = {},
) {
    val ready = link?.probe == PeerProbe.REACHABLE
    Story(
        if (ready) Scene.LINKED else Scene.DEVICES,
        stringResource(R.string.onboarding_watch_title),
        stringResource(R.string.onboarding_watch_body),
        stringResource(if (ready) R.string.action_continue else R.string.action_skip_for_now),
        onContinue,
    ) {
        WatchLinkCard(link, onRetry = onRetry, onOpenWatch = onOpenWatch)
    }
}

@Composable
fun OnboardingFlow(step: Int, move: (Int) -> Unit, onFinished: () -> Unit) {
    val ctx = LocalContext.current
    val profileVm: ProfileViewModel = koinViewModel()
    val profile by profileVm.profile.collectAsStateWithLifecycle()
    val watch: WatchLinkViewModel = koinViewModel()
    val link by watch.link.collectAsStateWithLifecycle()
    val monitoring: MonitoringSetupViewModel = koinViewModel()
    val current by monitoring.current.collectAsStateWithLifecycle()
    val emergencyVm: EmergencyViewModel = koinViewModel()
    val emergencyConfig by emergencyVm.config.collectAsStateWithLifecycle()
    val readiness by emergencyVm.readiness.collectAsStateWithLifecycle()
    val ready = emergencyConfig?.ready == true && readiness != EmergencyReadiness.OFF && readiness != EmergencyReadiness.NOT_SET_UP
    var notices by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notices = it
    }
    val configure = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        move(5)
    }
    LifecycleResumeEffect(step) {
        if (step >= 2) watch.refresh()
        notices = ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        emergencyVm.refresh(setup = true)
        onPauseOrDispose {}
    }
    val setupDone by koinViewModel<OnboardingViewModel>().monitoringSetup.collectAsStateWithLifecycle()
    val next = { move(step + 1) }
    val back = { move(step - 1) }
    BackHandler(step > 1, back)
    val connected = link?.probe == PeerProbe.REACHABLE
    var review by rememberSaveable { mutableIntStateOf(0) }
    if (step == 6 && review != 0) {
        BackHandler { review = 0 }
        when (review) {
            2 -> ConnectWatchScreen(link, watch::refresh, watch::openWatchApp) { review = 0 }
            3 -> MonitoringSetupRoute(onDone = { review = 0 }, onBack = { review = 0 }, revisit = true)
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        key(step) {
            when (step) {
                1 -> ProfileScreen(
                    setup = true,
                    profile = profile,
                    onSave = { profileVm.save(it, next) },
                )
                2 -> ConnectWatchScreen(link, watch::refresh, watch::openWatchApp, next)
                3 -> if (setupDone == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    MonitoringSetupRoute(onDone = next, onBack = back, revisit = (setupDone ?: 0) > 0)
                }
                4 -> Story(
                    Scene.CIRCLE,
                    stringResource(R.string.onboarding_contacts_title),
                    stringResource(R.string.onboarding_contacts_body),
                    stringResource(R.string.onboarding_contacts_action),
                    { configure.launch(EmergencyIntents.openHelp(ctx).setFlags(0)) },
                    next,
                )
                5 -> Story(
                    Scene.SHIELD,
                    stringResource(R.string.onboarding_notifications_title),
                    stringResource(
                        if (notices) R.string.onboarding_notifications_allowed else R.string.onboarding_notifications_needed,
                    ),
                    stringResource(
                        if (notices) R.string.action_continue else R.string.onboarding_notifications_continue_off,
                    ),
                    next,
                ) {
                    if (!notices) {
                        TonalPillButton(
                            stringResource(R.string.onboarding_notifications_allow),
                            onClick = {
                                if (Build.VERSION.SDK_INT >= 33) {
                                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    ctx.startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                                    )
                                }
                            },
                        )
                    }
                }
                else -> {
                    val name = profile?.preferredName?.takeIf { it.isNotBlank() }
                    Story(
                        Scene.COMPLETE,
                        if (name != null) {
                            stringResource(R.string.onboarding_complete_title_name, name)
                        } else {
                            stringResource(R.string.onboarding_complete_title)
                        },
                        "",
                        stringResource(R.string.onboarding_open_app),
                        {
                            ctx.getSharedPreferences("introduction", 0).edit().putBoolean("seen", true).apply()
                            onFinished()
                        },
                    ) {
                        SetupOverview(
                            connected,
                            current,
                            notices,
                            ready,
                            readinessText = stringResource(readiness.labelRes()),
                        ) { destination ->
                            when (destination) {
                                4 -> ctx.startActivity(EmergencyIntents.openHelp(ctx).setFlags(0))
                                5 -> ctx.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                                )
                                else -> review = destination
                            }
                        }
                    }
                }
            }
        }
        if (step != 3) {
            LinearProgressIndicator(
                progress = { step / 6f },
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .height(2.dp),
                color = HeartlineTheme.colors.ecg,
                trackColor = HeartlineTheme.colors.divider,
            )
        }
    }
}

/** Read-only tour for people who have already completed setup. */
@Composable
internal fun ExploreHeartline(exit: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    BackHandler { if (page == 0) exit() else page-- }
    val steps = listOf(
        Triple(Scene.DEVICES, R.string.explore_devices_title, R.string.explore_devices_body),
        Triple(Scene.MONITOR, R.string.explore_monitor_title, R.string.explore_monitor_body),
        Triple(Scene.CIRCLE, R.string.explore_circle_title, R.string.explore_circle_body),
        Triple(Scene.SHIELD, R.string.explore_privacy_title, R.string.explore_privacy_body),
    )
    val (scene, titleRes, bodyRes) = steps[page]
    key(page) {
        Story(
            scene,
            stringResource(titleRes),
            stringResource(bodyRes),
            stringResource(if (page == steps.lastIndex) R.string.action_done else R.string.action_continue),
            { if (page == steps.lastIndex) exit() else page++ },
            exit,
        )
    }
}

@Composable
internal fun SetupOverview(
    connected: Boolean,
    current: MonitorSettings?,
    notices: Boolean,
    ready: Boolean,
    readinessText: String? = null,
    edit: (Int) -> Unit,
) {
    val count = current?.run { listOf(heartActive, spo2Active, skinTempActive, stressActive).count { it } } ?: 0
    val lines = listOf(
        stringResource(R.string.onboarding_overview_watch) to stringResource(
            if (connected) R.string.onboarding_overview_watch_connected else R.string.onboarding_overview_watch_later,
        ),
        stringResource(R.string.onboarding_overview_monitoring) to when {
            current == null -> stringResource(R.string.onboarding_overview_monitoring_checking)
            !current.heartMonitoring -> stringResource(R.string.state_off)
            else -> stringResource(R.string.onboarding_overview_monitoring_selected, count)
        },
        stringResource(R.string.onboarding_overview_notifications) to stringResource(
            if (notices) R.string.emergency_state_allowed else R.string.state_off,
        ),
        stringResource(R.string.onboarding_overview_emergency) to (
            readinessText ?: stringResource(
                if (ready) R.string.onboarding_overview_emergency_ready else R.string.onboarding_overview_emergency_off,
            )
            ),
    )
    RoundedCard(contentPadding = 0.dp) {
        lines.forEachIndexed { index, (label, value) ->
            CardRow(
                label,
                subtitle = value,
                trailing = {
                    Icon(
                        androidx.compose.material.icons.Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = HeartlineTheme.colors.onSurfaceVariant,
                    )
                },
                showDivider = index < lines.lastIndex,
                onClick = { edit(listOf(2, 3, 5, 4)[index]) },
            )
        }
    }
}
