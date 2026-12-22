// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.help

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.heartline.wear.R

/**
 * Receives live `/hl/v1/help` messages from the phone and renders watch-side notifications and status
 * text using watch XML resources so locale changes apply consistently on both devices.
 *
 * Lives outside `ui/` to preserve architectural boundaries; `HelpActivity`'s class is injected from
 * `WearModule`.
 */
class WatchHelpStore(
    private val context: Context,
    private val helpActivityClass: Class<out Activity>,
) {
    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    fun activeDueMs(): Long = prefs.getLong(KEY_DUE, 0L)

    fun currentId(): String = prefs.getString(KEY_ID, "").orEmpty()

    fun replyId(): String = prefs.getString(KEY_REPLY, "").orEmpty()

    fun replyStatusCode(): String = prefs.getString(KEY_STATUS, "").orEmpty()

    fun shouldShowGuide(): Boolean =
        prefs.getBoolean(KEY_GUIDE, false) && !prefs.getBoolean(KEY_LEARNED, false)

    fun markGuideSeen() {
        prefs.edit().putBoolean(KEY_LEARNED, true).apply()
    }

    fun openHelpIntent(ctx: Context = context, cancelId: String? = null): Intent =
        Intent(ctx, helpActivityClass).apply {
            if (cancelId != null) putExtra(EXTRA_CANCEL_ID, cancelId)
        }

    @SuppressLint("MissingPermission")
    fun receive(data: String) {
        val parts = data.split('|')
        if (parts.size < 3) return
        when (parts[0]) {
            "guide" -> {
                prefs.edit().putBoolean(KEY_GUIDE, parts[2] == "on").apply()
            }
            "end" -> {
                val edit = prefs.edit()
                    .putString(KEY_REPLY, parts[1])
                    .putString(KEY_STATUS, parts[2])
                if (prefs.getString(KEY_ID, "") == parts[1]) {
                    notifications.cancel(NOTICE_ID)
                    edit.remove(KEY_DUE)
                }
                edit.apply()
            }
            "start" -> {
                if (parts.size != 4 || parts[1] == prefs.getString(KEY_REPLY, "")) return
                if (
                    parts[1].startsWith(PRACTICE_PREFIX) &&
                    prefs.getLong(KEY_DUE, 0L) > System.currentTimeMillis() &&
                    !prefs.getString(KEY_ID, "").orEmpty().startsWith(PRACTICE_PREFIX)
                ) {
                    return
                }
                val due = parts[2].toLongOrNull() ?: return
                val left = due - System.currentTimeMillis()
                if (left !in 1L..62_000L) return
                prefs.edit()
                    .putString(KEY_ID, parts[1])
                    .putLong(KEY_DUE, due)
                    .apply()
                notifications.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.help_channel_name),
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
                val open = PendingIntent.getActivity(
                    context,
                    NOTICE_ID,
                    openHelpIntent(cancelId = parts[1]),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val isPractice = parts[1].startsWith(PRACTICE_PREFIX)
                notifications.notify(
                    NOTICE_ID,
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_heart)
                        .setContentTitle(triggerText(parts[3]))
                        .setContentText(context.getString(if (isPractice) R.string.help_practice_banner else R.string.help_notify_cancel_hint))
                        .setLocalOnly(true)
                        .setContentIntent(open)
                        .setUsesChronometer(true)
                        .setWhen(due)
                        .setChronometerCountDown(true)
                        .setTimeoutAfter(left)
                        .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                        .build(),
                )
            }
        }
    }

    /** Resolves typed wire trigger codes from the phone into localized watch strings. */
    fun triggerText(code: String): String = context.getString(
        when (code) {
            "HIGH" -> R.string.help_trigger_high
            "LOW" -> R.string.help_trigger_low
            "OXYGEN" -> R.string.help_trigger_oxygen
            "PRESSURE" -> R.string.help_trigger_pressure
            "SOS" -> R.string.help_trigger_sos
            "SAFE" -> R.string.help_trigger_safe
            "TEST" -> R.string.help_trigger_test
            "PRACTICE" -> R.string.help_trigger_practice
            else -> R.string.help_label
        },
    )

    /** Resolves typed wire phase codes from the phone into localized watch status strings. */
    fun statusText(code: String): String = context.getString(
        when (code) {
            "Submitted" -> R.string.help_phase_submitted
            "Check delivery" -> R.string.help_phase_check_delivery
            "Cancelled" -> R.string.help_phase_cancelled
            "Expired" -> R.string.help_phase_expired
            "Unavailable" -> R.string.help_phase_unavailable
            "Replaced by SOS" -> R.string.help_phase_replaced_by_sos
            "Too late" -> R.string.help_phase_too_late
            "Practice complete" -> R.string.help_phase_practice_complete
            "Review contacts" -> R.string.help_phase_review_contacts
            "Finish setup" -> R.string.help_phase_finish_setup
            "No active contacts" -> R.string.help_phase_no_active
            "Already requested" -> R.string.help_phase_already_requested
            "Confirm on phone" -> R.string.help_phase_confirm_on_phone
            else -> R.string.help_status_check_phone
        },
    )

    /** True when the typed wire status code means SMS help did not go through and calling directly may help. */
    fun shouldOfferDialer(statusCode: String): Boolean = statusCode in DIALER_CODES

    fun clear() {
        notifications.cancel(NOTICE_ID)
        prefs.edit().clear().apply()
    }

    companion object {
        const val HELP_PATH = "/hl/v1/help"
        const val HELP_ACTIVITY_CLASS = "com.heartline.wear.ui.help.HelpActivity"
        const val PREFS_NAME = "help"
        const val KEY_GUIDE = "guide"
        const val KEY_LEARNED = "learned"
        const val KEY_ID = "id"
        const val KEY_DUE = "due"
        const val KEY_REPLY = "reply"
        const val KEY_STATUS = "status"
        const val EXTRA_CANCEL_ID = "cancelId"
        const val NOTICE_ID = 7198
        private const val CHANNEL_ID = "help"
        private const val PRACTICE_PREFIX = "practice-"
        private val DIALER_CODES = setOf(
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Confirm on phone",
            "Unavailable",
            "Check delivery",
            "Expired",
        )
    }
}
