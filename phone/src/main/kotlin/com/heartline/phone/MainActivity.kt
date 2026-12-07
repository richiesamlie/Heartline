// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import android.Manifest
import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.TileService
import com.heartline.phone.nav.PhoneNav
import com.heartline.phone.nav.PhoneRoutes
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.heartline.datalayer.DeepLinks
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.phone.ui.onboarding.OnboardingViewModel
import com.heartline.phone.ui.onboarding.OnboardingFlow
import com.heartline.phone.ui.legal.TermsGate
import com.heartline.shared.AppInfo
import org.koin.androidx.compose.koinViewModel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.heartline.phone.ui.HeartlineApp
import com.heartline.phone.ui.theme.HeartlineTheme

class MainActivity : ComponentActivity() {
    /** heartline://phone/<route> from the watch or a notification; consumed once navigated. */
    private var deepLink by mutableStateOf<String?>(null)
    private var trustedDeepLink by mutableStateOf(false)
    private var openAlerts by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val internal = InternalLaunchBridge.consume(intent.getStringExtra(PhoneNav.EXTRA_INTERNAL_NONCE))
        if (internal != null) {
            internal.route?.let {
                deepLink = it
                trustedDeepLink = true
            }
            if (internal.openAlerts) openAlerts = true
            return
        }
        if (intent.action == TileService.ACTION_QS_TILE_PREFERENCES) {
            deepLink = PhoneRoutes.SETTINGS
            trustedDeepLink = true
            return
        }
        DeepLinks.route(intent.data, DeepLinks.PHONE_HOST)?.let {
            deepLink = it
            trustedDeepLink = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DEEP_LINK, deepLink)
        outState.putBoolean(KEY_TRUSTED_DEEP_LINK, trustedDeepLink)
        outState.putBoolean(KEY_OPEN_ALERTS, openAlerts)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            applyIntent(intent)
        } else {
            deepLink = savedInstanceState.getString(KEY_DEEP_LINK)
            trustedDeepLink = savedInstanceState.getBoolean(KEY_TRUSTED_DEEP_LINK, false)
            openAlerts = savedInstanceState.getBoolean(KEY_OPEN_ALERTS, false)
        }
        setContent {
            HeartlineTheme {
                // Heart alerts are mirrored as phone notifications (Android 13+ needs consent).
                val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
                val onboarding: OnboardingViewModel = koinViewModel()
                val onboarded by onboarding.onboarded.collectAsStateWithLifecycle()
                val acceptedTerms by onboarding.acceptedTerms.collectAsStateWithLifecycle()
                val monitoringSetup by onboarding.monitoringSetup.collectAsStateWithLifecycle()
                val terms = acceptedTerms
                when {
                    onboarded == null || terms == null || monitoringSetup == null -> Unit
                    // Before anything else, and again whenever the terms change.
                    terms < AppInfo.TERMS_VERSION -> TermsGate(updated = terms > 0, onAccept = onboarding::acceptTerms, onDecline = ::finish)
                    onboarded == false -> OnboardingFlow(onFinished = onboarding::finish)
                    // Once after an update that asks something new: until answered, monitoring runs as it was.
                    monitoringSetup != null && monitoringSetup!! < com.heartline.shared.hr.MonitorSettings.SETUP_VERSION ->
                        com.heartline.phone.ui.onboarding.MonitoringSetupRoute(onDone = {})
                    else -> {
                        LaunchedEffect(Unit) {
                            if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        HeartlineApp(
                            openAlerts = openAlerts,
                            onAlertsHandled = { openAlerts = false },
                            deepLink = deepLink,
                            trustedDeepLink = trustedDeepLink,
                            onDeepLinkHandled = {
                                deepLink = null
                                trustedDeepLink = false
                            },
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val KEY_DEEP_LINK = "deep_link"
        const val KEY_TRUSTED_DEEP_LINK = "trusted_deep_link"
        const val KEY_OPEN_ALERTS = "open_alerts"
    }
}
