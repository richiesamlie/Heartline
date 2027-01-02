// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.ActivityManager
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.android.gms.common.GoogleApiAvailability
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.emergency.LocationQuality
import com.heartline.phone.emergency.Point
import com.heartline.phone.emergency.allowed
import com.heartline.phone.emergency.current
import com.heartline.phone.emergency.locationQuality
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.phone.ui.theme.LocalReduceMotion
import kotlinx.coroutines.delay

@StringRes
internal fun LocationQuality.labelRes(): Int = when (this) {
    LocationQuality.EXCELLENT -> R.string.emergency_loc_quality_excellent
    LocationQuality.VERY_GOOD -> R.string.emergency_loc_quality_very_good
    LocationQuality.GOOD -> R.string.emergency_loc_quality_good
    LocationQuality.APPROXIMATE -> R.string.emergency_loc_quality_approximate
    LocationQuality.LOW -> R.string.emergency_loc_quality_low
    LocationQuality.VERY_LOW -> R.string.emergency_loc_quality_very_low
    LocationQuality.UNRELIABLE -> R.string.emergency_loc_quality_unreliable
}

@Composable
internal fun LocationRadar(point: Point?, searching: Boolean, age: Long) {
    val colors = HeartlineTheme.colors
    val reduced = LocalReduceMotion.current
    val accent = when {
        point == null -> colors.onSurfaceVariant
        point.accuracy <= 25 -> colors.statusNormal
        point.accuracy <= 50 -> colors.spo2
        point.accuracy <= 250 -> colors.statusWarn
        else -> colors.statusAlert
    }
    val radius by animateFloatAsState(
        targetValue = (point?.accuracy ?: 500).coerceIn(10, 500) / 500f,
        animationSpec = tween(if (reduced) 0 else 420),
        label = "Uncertainty",
    )
    val phase = if (searching && !reduced) {
        rememberInfiniteTransition(label = "Scan").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2_000, easing = LinearEasing)),
            label = "Wave",
        ).value
    } else {
        0f
    }
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Canvas(Modifier.size(136.dp)) {
            val r = size.minDimension / 2f
            repeat(3) {
                drawCircle(accent.copy(alpha = 0.17f), r * (it + 1) / 3f, style = Stroke(1.dp.toPx()))
            }
            drawCircle(accent.copy(alpha = 0.12f), r * (0.18f + radius * 0.8f))
            if (phase > 0f) {
                drawCircle(accent.copy(alpha = 1f - phase), r * phase, style = Stroke(2.dp.toPx()))
            }
            drawCircle(accent, 6.dp.toPx())
            val satellite = center + Offset(0.53f * r, -0.53f * r)
            drawLine(accent, center, satellite, 1.dp.toPx())
            drawCircle(accent, 4.dp.toPx(), satellite)
            for (sign in listOf(-1f, 1f)) {
                drawLine(
                    accent,
                    satellite + Offset(sign * 6.dp.toPx(), sign * 6.dp.toPx()),
                    satellite + Offset(sign * 14.dp.toPx(), sign * 14.dp.toPx()),
                    6.dp.toPx(),
                )
            }
        }
        Text(
            text = when {
                point != null -> stringResource(R.string.emergency_loc_accuracy_meters, point.accuracy)
                searching -> stringResource(R.string.emergency_loc_finding)
                else -> stringResource(R.string.emergency_loc_test_heading)
            },
            style = MaterialTheme.typography.headlineMedium,
        )
        if (point != null) {
            Text(stringResource(locationQuality(point.accuracy).labelRes()), color = accent)
            Text(
                stringResource(R.string.emergency_loc_source_age, point.source, age / 1_000L),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun LocationCheck(
    track: suspend (Long, (Point) -> Unit) -> Unit,
    request: () -> Unit,
) {
    val ctx = LocalContext.current
    var running by remember { mutableStateOf(false) }
    var point by remember { mutableStateOf<Point?>(null) }
    var age by remember { mutableLongStateOf(0L) }
    var hintRes by remember { mutableIntStateOf(R.string.emergency_loc_hint_intro) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose {
            running = false
            resumed = false
            point = null
        }
    }
    if (!resumed) return
    val enabled = runCatching {
        LocationManagerCompat.isLocationEnabled(ctx.getSystemService(LocationManager::class.java))
    }.getOrDefault(false)
    val fine = ctx.allowed(ACCESS_FINE_LOCATION)
    val coarse = ctx.allowed(ACCESS_COARSE_LOCATION)
    LaunchedEffect(running) {
        if (running) {
            track(30_000L) { point = it }
            running = false
            hintRes = if (point == null) R.string.emergency_loc_hint_no_fix else R.string.emergency_loc_hint_result
        }
    }
    LaunchedEffect(point) {
        val current = point ?: return@LaunchedEffect
        while (current.current(ctx)) {
            age = current.age(System.currentTimeMillis(), SystemClock.elapsedRealtime())
            delay(1_000L)
        }
        point = null
    }
    fun open(intent: Intent) {
        if (runCatching { ctx.startActivity(intent) }.isFailure) hintRes = R.string.emergency_loc_hint_no_app
    }
    RoundedCard {
        LocationRadar(point, running, age)
        Text(stringResource(hintRes))
        TonalPillButton(
            text = stringResource(
                when {
                    !enabled -> R.string.emergency_loc_btn_turn_on
                    !coarse -> R.string.emergency_loc_btn_allow
                    running -> R.string.emergency_loc_btn_stop
                    else -> R.string.emergency_loc_btn_start
                },
            ),
            onClick = {
                when {
                    !enabled -> open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    !coarse -> request()
                    running -> {
                        running = false
                        hintRes = R.string.emergency_loc_hint_stopped
                    }
                    else -> {
                        point = null
                        hintRes = R.string.emergency_loc_hint_checking
                        running = true
                    }
                }
            },
        )
        point?.let { current ->
            TextButton(
                onClick = {
                    if (current.current(ctx)) {
                        open(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${current.coordinates}?q=${current.coordinates}")))
                    }
                },
            ) {
                Text(stringResource(R.string.emergency_loc_open_maps))
            }
        }
    }
    RoundedCard {
        val onLabel = stringResource(R.string.state_on)
        val offLabel = stringResource(R.string.state_off)
        Text(stringResource(R.string.emergency_loc_services_row, if (enabled) onLabel else offLabel))
        Text(
            stringResource(
                R.string.emergency_loc_access_row,
                stringResource(
                    when {
                        fine -> R.string.emergency_state_precise
                        coarse -> R.string.emergency_state_approximate
                        else -> R.string.state_off
                    },
                ),
            ),
        )
        if (!fine) {
            TonalPillButton(stringResource(R.string.emergency_loc_review_precise), request)
        }
        if (BuildConfig.DIRECT_SMS && !ctx.allowed(ACCESS_BACKGROUND_LOCATION) && Build.VERSION.SDK_INT >= 29) {
            Text(stringResource(R.string.emergency_loc_bg_hint))
        }
        if (BuildConfig.DIRECT_SMS && Build.VERSION.SDK_INT >= 29) {
            Text(
                stringResource(
                    R.string.emergency_loc_bg_row,
                    stringResource(if (ctx.allowed(ACCESS_BACKGROUND_LOCATION)) R.string.emergency_state_allowed else R.string.state_off),
                ),
            )
        }
        val available = runCatching { GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == 0 }.getOrDefault(false)
        Text(
            stringResource(
                R.string.emergency_loc_gms_row,
                stringResource(if (available) R.string.emergency_state_available else R.string.emergency_loc_gms_fallback),
            ),
        )
        val activityManager = ctx.getSystemService(ActivityManager::class.java)
        val limited = Build.VERSION.SDK_INT >= 28 && runCatching { activityManager.isBackgroundRestricted }.getOrDefault(false)
        val powerSave = runCatching { ctx.getSystemService(PowerManager::class.java).isPowerSaveMode }.getOrDefault(false)
        Text(
            stringResource(
                R.string.emergency_loc_battery_row,
                stringResource(
                    when {
                        limited -> R.string.emergency_loc_battery_restricted
                        powerSave -> R.string.emergency_loc_battery_saver
                        else -> R.string.emergency_loc_battery_normal
                    },
                ),
            ),
        )
        if (BuildConfig.DIRECT_SMS) {
            Text(stringResource(R.string.emergency_loc_watch_gps_tip))
        }
        TonalPillButton(
            stringResource(R.string.emergency_loc_review_android),
            onClick = {
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            },
        )
    }
}
