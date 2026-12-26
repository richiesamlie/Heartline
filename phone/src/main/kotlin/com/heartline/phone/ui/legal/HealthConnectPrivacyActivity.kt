// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.legal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.heartline.phone.ui.theme.AppTheme

/**
 * Displays Heartline's bundled privacy policy when the user taps the privacy link or permission
 * usage entry inside Android Health Connect.
 */
class HealthConnectPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                var current by rememberSaveable { mutableStateOf(BundledDoc.PRIVACY.route) }
                val doc = BundledDoc.fromRoute(current) ?: BundledDoc.PRIVACY
                val goBack = {
                    if (doc != BundledDoc.PRIVACY) {
                        current = BundledDoc.PRIVACY.route
                    } else {
                        finish()
                    }
                }
                BackHandler(onBack = goBack)
                LegalDocumentScreen(
                    doc = doc,
                    onBack = goBack,
                    onOpenDoc = { current = it.route },
                )
            }
        }
    }
}
