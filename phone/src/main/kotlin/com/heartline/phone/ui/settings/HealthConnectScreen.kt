// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.settings

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.heartline.bubbles.icons.Bedtime
import com.heartline.bubbles.icons.HealthAndSafety
import com.heartline.bubbles.icons.MonitorHeart
import com.heartline.bubbles.icons.MonitorWeight
import com.heartline.bubbles.icons.PersonOutline
import com.heartline.bubbles.icons.Speed
import com.heartline.bubbles.icons.Sync
import com.heartline.bubbles.icons.Thermostat
import com.heartline.bubbles.icons.WaterDrop
import com.heartline.phone.R
import com.heartline.phone.healthconnect.HealthConnectAvailability
import com.heartline.phone.healthconnect.HealthConnectStatus
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.IconBadge
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.SectionHeader
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.theme.HeartlineTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import androidx.compose.ui.unit.dp

/** Settings screen for optional, off-by-default on-device Android Health Connect sync. */
@Composable
fun HealthConnectScreen(
    status: HealthConnectStatus,
    onBack: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleImportProfile: (Boolean) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStore: () -> Unit,
    onSyncNow: () -> Unit,
) {
    val colors = HeartlineTheme.colors
    val context = LocalContext.current

    fun openSafe(action: () -> Unit) {
        runCatching { action() }.onFailure {
            Toast.makeText(context, R.string.hc_open_error, Toast.LENGTH_LONG).show()
        }
    }

    ReachabilityScaffold(title = stringResource(R.string.hc_title), onBack = onBack) {
        when (status.availability) {
            HealthConnectAvailability.UNAVAILABLE -> {
                item {
                    RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                        CardRow(
                            title = stringResource(R.string.hc_unavailable_title),
                            subtitle = stringResource(R.string.hc_unavailable_body),
                            subtitleMaxLines = Int.MAX_VALUE,
                            leading = { IconBadge(Icons.Rounded.HealthAndSafety, colors.onSurfaceVariant) },
                        )
                    }
                }
            }
            HealthConnectAvailability.UPDATE_REQUIRED -> {
                item {
                    RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                        CardRow(
                            title = stringResource(R.string.hc_update_title),
                            subtitle = stringResource(R.string.hc_update_body),
                            subtitleMaxLines = Int.MAX_VALUE,
                            leading = { IconBadge(Icons.Rounded.HealthAndSafety, colors.statusWarn) },
                            onClick = { openSafe(onOpenStore) },
                        )
                    }
                }
            }
            HealthConnectAvailability.AVAILABLE -> {
                item {
                    RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                        SwitchRow(
                            title = stringResource(R.string.hc_sync_toggle),
                            subtitle = stringResource(
                                if (status.enabled) R.string.hc_sync_toggle_on else R.string.hc_sync_toggle_off,
                            ),
                            leading = { IconBadge(Icons.Rounded.HealthAndSafety, colors.primary) },
                            checked = status.enabled,
                            onChange = onToggleEnabled,
                            showDivider = true,
                        )
                        val accessTitle = when {
                            status.hasAllRequestedPermissions -> R.string.hc_manage_access
                            status.needsSettingsRedirect -> R.string.hc_open_settings
                            else -> R.string.hc_grant_access
                        }
                        val accessSub = when {
                            status.hasAllRequestedPermissions -> stringResource(R.string.hc_access_all_granted)
                            status.hasAnyWritePermission -> stringResource(
                                R.string.hc_access_partial,
                                status.grantedPermissions.count { it in status.requiredWritePermissions },
                                status.requiredWritePermissions.size,
                            )
                            status.needsSettingsRedirect -> stringResource(R.string.hc_access_denied_twice)
                            else -> stringResource(R.string.hc_access_needed)
                        }
                        CardRow(
                            title = stringResource(accessTitle),
                            subtitle = accessSub,
                            subtitleMaxLines = Int.MAX_VALUE,
                            onClick = {
                                if (status.hasAllRequestedPermissions || status.needsSettingsRedirect) {
                                    openSafe(onOpenSettings)
                                } else {
                                    onRequestPermissions()
                                }
                            },
                            showDivider = true,
                        )
                        val syncSub = when {
                            status.syncing -> stringResource(R.string.hc_syncing)
                            status.lastError != null -> stringResource(R.string.hc_last_error, status.lastError)
                            status.lastSyncMs > 0L -> stringResource(
                                R.string.hc_last_synced,
                                formatSyncTime(status.lastSyncMs),
                                status.lastSyncedCount,
                            )
                            else -> stringResource(R.string.hc_never_synced)
                        }
                        CardRow(
                            title = stringResource(R.string.hc_sync_now),
                            subtitle = syncSub,
                            subtitleMaxLines = Int.MAX_VALUE,
                            leading = { IconBadge(Icons.Rounded.Sync, colors.body) },
                            onClick = if (status.enabled && status.hasAnyWritePermission && !status.syncing) onSyncNow else null,
                        )
                    }
                }
                item {
                    RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                        SwitchRow(
                            title = stringResource(R.string.hc_import_profile),
                            subtitle = stringResource(R.string.hc_import_profile_sub),
                            leading = { IconBadge(Icons.Rounded.PersonOutline, colors.bp) },
                            checked = status.importProfile,
                            onChange = onToggleImportProfile,
                        )
                    }
                }
            }
        }

        item { SectionHeader(stringResource(R.string.hc_what_syncs)) }
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                CardRow(
                    title = stringResource(R.string.hc_type_hr_title),
                    subtitle = stringResource(R.string.hc_type_hr_sub),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconBadge(Icons.Rounded.MonitorHeart, colors.heartRate) },
                    showDivider = true,
                )
                CardRow(
                    title = stringResource(R.string.hc_type_bp_title),
                    subtitle = stringResource(R.string.hc_type_bp_sub),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconBadge(Icons.Rounded.Speed, colors.bp) },
                    showDivider = true,
                )
                CardRow(
                    title = stringResource(R.string.hc_type_spo2_title),
                    subtitle = stringResource(R.string.hc_type_spo2_sub),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconBadge(Icons.Rounded.WaterDrop, colors.spo2) },
                    showDivider = true,
                )
                if (status.skinTemperatureSupported) {
                    CardRow(
                        title = stringResource(R.string.hc_type_temp_title),
                        subtitle = stringResource(R.string.hc_type_temp_sub),
                        subtitleMaxLines = Int.MAX_VALUE,
                        leading = { IconBadge(Icons.Rounded.Thermostat, colors.temp) },
                        showDivider = true,
                    )
                }
                CardRow(
                    title = stringResource(R.string.hc_type_sleep_title),
                    subtitle = stringResource(R.string.hc_type_sleep_sub),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconBadge(Icons.Rounded.Bedtime, colors.sleep) },
                    showDivider = true,
                )
                CardRow(
                    title = stringResource(R.string.hc_type_body_title),
                    subtitle = stringResource(R.string.hc_type_body_sub),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconBadge(Icons.Rounded.MonitorWeight, colors.body) },
                )
            }
        }
        item { SettingsHint(stringResource(R.string.hc_privacy_note)) }
        item { SettingsHint(stringResource(R.string.hc_not_synced_note)) }
    }
}

private fun formatSyncTime(epochMs: Long): String {
    val dt = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDateTime()
    return dt.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
}

@Composable
internal fun healthConnectSummary(status: HealthConnectStatus?): String = when {
    status == null -> stringResource(R.string.state_off)
    status.availability == HealthConnectAvailability.UNAVAILABLE -> stringResource(R.string.hc_status_unavailable)
    status.availability == HealthConnectAvailability.UPDATE_REQUIRED -> stringResource(R.string.hc_status_update)
    !status.enabled -> stringResource(R.string.state_off)
    status.syncing -> stringResource(R.string.hc_syncing)
    status.hasAnyWritePermission -> stringResource(R.string.state_on)
    else -> stringResource(R.string.hc_status_needs_access)
}
