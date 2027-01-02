// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.SEND_SMS
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.emergency.EmergencyIntents
import com.heartline.phone.emergency.OVERLAY_PREFS
import com.heartline.phone.emergency.alertable
import com.heartline.phone.emergency.allowed
import com.heartline.phone.emergency.direct
import com.heartline.phone.emergency.exact
import com.heartline.phone.emergency.reviewedAccess
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.WatchLinkViewModel
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun AccessReview(
    afterUpdate: Boolean = false,
    viewModel: EmergencyViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("access", 0) }
    var seen by remember { mutableStateOf(prefs.getInt("reviewed", -1) == BuildConfig.VERSION_CODE) }
    if (afterUpdate && seen) return
    val config by viewModel.config.collectAsStateWithLifecycle()
    val failed by viewModel.loadFailed.collectAsStateWithLifecycle()
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        revision++
        viewModel.refresh()
        onPauseOrDispose { }
    }
    val p = config
    if (p == null && !failed) return
    val sms = BuildConfig.DIRECT_SMS && p != null && p.active.isNotEmpty()
    val location = p?.locationSelected() == true
    val notifications = remember(revision) { context.alertable() }
    val precise = remember(revision) { context.allowed(ACCESS_FINE_LOCATION) }
    val automatic = sms && p.triggers.isNotEmpty()
    val background = remember(revision) {
        !BuildConfig.DIRECT_SMS || Build.VERSION.SDK_INT < 29 || context.allowed(ACCESS_BACKGROUND_LOCATION)
    }
    val overlayMissing = remember(revision) {
        BuildConfig.DIRECT_SMS &&
            context.getSharedPreferences(OVERLAY_PREFS, 0).getBoolean("enabled", false) &&
            !Settings.canDrawOverlays(context)
    }
    val directMissing = remember(revision, p) {
        sms && (p.direct || automatic) && !context.direct(p)
    }
    val exactMissing = remember(revision, p) {
        automatic && !context.exact()
    }
    val missing = overlayMissing ||
        failed ||
        !notifications ||
        (location && !precise) ||
        directMissing ||
        exactMissing ||
        (automatic && location && p.backgroundLocation && !background)
    if (afterUpdate && !missing) {
        LaunchedEffect(Unit) {
            context.reviewedAccess()
            seen = true
        }
        return
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        revision++
    }
    val host = LocalActivity.current
    fun open(intent: Intent) {
        error = runCatching { context.startActivity(intent) }.isFailure
    }
    fun settings() = open(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
    fun ask(permission: String) {
        if (
            context.allowed(permission) ||
            (prefs.getBoolean(permission, false) && host?.shouldShowRequestPermissionRationale(permission) == false)
        ) {
            settings()
            return
        }
        prefs.edit().putBoolean(permission, true).apply()
        request.launch(
            if (permission == ACCESS_FINE_LOCATION) {
                arrayOf(ACCESS_COARSE_LOCATION, permission)
            } else {
                arrayOf(permission)
            },
        )
    }
    AccessCard(
        notifications = notifications,
        needsSms = sms && !context.allowed(SEND_SMS),
        needsPrecise = location && !precise,
        onNotifications = {
            if (Build.VERSION.SDK_INT >= 33 && !context.allowed(POST_NOTIFICATIONS)) {
                ask(POST_NOTIFICATIONS)
            } else {
                open(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                )
            }
        },
        onSms = { ask(SEND_SMS) },
        onLocation = { ask(ACCESS_FINE_LOCATION) },
    ) {
        if (failed) Text(stringResource(R.string.access_contacts_load_failed))
        if (overlayMissing) Text(stringResource(R.string.access_overlay_missing))
        if (sms && p.direct && !context.direct(p)) Text(stringResource(R.string.access_sms_sim_review))
        if (exactMissing) Text(stringResource(R.string.access_alarms_review))
        if (automatic && location && precise && !background) Text(stringResource(R.string.access_bg_location_review))
        TonalPillButton(
            stringResource(R.string.access_delivery_panel),
            { open(EmergencyIntents.openHelp(context, delivery = true)) },
        )
        if (!afterUpdate) {
            val watch: WatchLinkViewModel = koinViewModel()
            TonalPillButton(stringResource(R.string.access_watch_sensors), { watch.openWatchApp() })
        }
        if (error) Text(stringResource(R.string.emergency_open_settings_hint))
        if (afterUpdate) {
            TextButton({
                context.reviewedAccess()
                seen = true
            }) {
                Text(stringResource(R.string.access_dismiss_version))
            }
        }
    }
}

@Composable
internal fun AccessCard(
    notifications: Boolean,
    needsSms: Boolean,
    needsPrecise: Boolean,
    onNotifications: () -> Unit,
    onSms: () -> Unit,
    onLocation: () -> Unit,
    extra: @Composable () -> Unit,
) {
    RoundedCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.access_card_title), style = MaterialTheme.typography.titleMedium)
            if (notifications) {
                Text(stringResource(R.string.access_notifications_allowed))
            } else {
                TonalPillButton(stringResource(R.string.access_review_notifications), onNotifications)
            }
            if (needsSms) {
                Text(stringResource(R.string.access_sms_rationale))
                TonalPillButton(stringResource(R.string.emergency_allow_sms), onSms)
            }
            if (needsPrecise) {
                Text(stringResource(R.string.access_location_rationale))
                TonalPillButton(stringResource(R.string.emergency_allow_precise_location), onLocation)
            }
            extra()
        }
    }
}
