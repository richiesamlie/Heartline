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
import com.heartline.shared.sync.Protocol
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
    private val onStopGps: (String) -> Unit = {},
) {
    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    fun activeDueMs(): Long = prefs.getLong(KEY_DUE, 0L)

    fun currentId(): String = prefs.getString(KEY_ID, "").orEmpty()

    fun replyId(): String = prefs.getString(KEY_REPLY, "").orEmpty()

    fun replyStatusCode(): String = prefs.getString(KEY_STATUS, "").orEmpty()

    fun hasResult(id: String): Boolean = prefs.contains("$PREFIX_RESULT$id")

    fun resultCode(id: String): String = prefs.getString("$PREFIX_RESULT$id", "").orEmpty()

    fun resultReceivedAt(id: String): Long = prefs.getLong("$PREFIX_RECEIVED$id", 0L)

    fun isSubmitted(id: String): Boolean = prefs.getString(KEY_SUBMITTED, null) == id

    fun markSubmitted(id: String) {
        prefs.edit().putString(KEY_SUBMITTED, id).apply()
    }

    fun isTerminalStatus(code: String): Boolean = code in TERMINAL_CODES

    fun canCheckStatus(code: String): Boolean = code !in FINAL_RECEIPT_CODES

    fun shouldStopGps(code: String): Boolean = code in STOP_GPS_CODES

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
    @Synchronized
    fun receive(data: String) {
        val parts = data.split('|')
        if (parts.size < 3) return
        when (parts[0]) {
            "guide" -> {
                prefs.edit().putBoolean(KEY_GUIDE, parts[2] == "on").apply()
            }
            "end" -> {
                val id = parts[1]
                if (!Protocol.isSafeId(id)) return
                val code = parts[2]
                val rank = parts.getOrNull(3)?.toIntOrNull() ?: if (code == "Submitting") 1 else 2
                if (
                    rank == 0 &&
                    code == "Unavailable" &&
                    prefs.getString(KEY_ID, "") == id &&
                    prefs.getLong(KEY_DUE, 0L) > System.currentTimeMillis()
                ) {
                    return
                }
                if (code in STOP_GPS_CODES) onStopGps(id)
                if (rank < prefs.getInt("$PREFIX_RANK$id", -1)) return
                val now = System.currentTimeMillis()
                val edit = prefs.edit()
                    .putString(KEY_REPLY, id)
                    .putString(KEY_STATUS, code)
                    .putString("$PREFIX_RESULT$id", code)
                    .putInt("$PREFIX_RANK$id", rank)
                    .putLong("$PREFIX_RECEIVED$id", now)
                prefs.all.forEach { (key, time) ->
                    if (key.startsWith(PREFIX_RECEIVED) && time is Long && now - time > STALE_RESULT_MS && key != "$PREFIX_RECEIVED$id") {
                        val old = key.removePrefix(PREFIX_RECEIVED)
                        edit.remove(key).remove("$PREFIX_RESULT$old").remove("$PREFIX_RANK$old")
                    }
                }
                if (prefs.getString(KEY_ID, "") == id) {
                    notifications.cancel(NOTICE_ID)
                    edit.remove(KEY_DUE)
                }
                edit.apply()
            }
            "start" -> {
                if (parts.size != 4 || !Protocol.isSafeId(parts[1]) || prefs.getInt("$PREFIX_RANK${parts[1]}", -1) > 0) return
                if (
                    parts[1].startsWith(PRACTICE_PREFIX) &&
                    prefs.getLong(KEY_DUE, 0L) > System.currentTimeMillis() &&
                    !prefs.getString(KEY_ID, "").orEmpty().startsWith(PRACTICE_PREFIX)
                ) {
                    return
                }
                val due = parts[2].toLongOrNull() ?: return
                val now = System.currentTimeMillis()
                val left = due - now
                if (left !in 1L..70_000L) return
                val clampedLeft = minOf(left, 60_000L)
                val clampedDue = now + clampedLeft
                val existingDue = prefs.getLong(KEY_DUE, 0L)
                val existingId = prefs.getString(KEY_ID, "").orEmpty()
                if (existingDue > now && existingDue > clampedDue && existingId != parts[1] && !existingId.startsWith(PRACTICE_PREFIX)) {
                    return
                }
                val edit = prefs.edit()
                    .putString(KEY_ID, parts[1])
                    .putLong(KEY_DUE, clampedDue)
                if (prefs.getInt("$PREFIX_RANK${parts[1]}", -1) == 0) {
                    edit.remove("$PREFIX_RESULT${parts[1]}")
                        .remove("$PREFIX_RANK${parts[1]}")
                        .remove("$PREFIX_RECEIVED${parts[1]}")
                }
                edit.apply()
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
                        .setWhen(clampedDue)
                        .setChronometerCountDown(true)
                        .setTimeoutAfter(clampedLeft)
                        .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                        .build(),
                )
            }
        }
    }

    /** Resolves typed wire trigger codes (single or comma-separated) into localized watch strings. */
    fun triggerText(code: String): String {
        val codes = code.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return if (codes.isEmpty()) {
            context.getString(R.string.help_label)
        } else {
            codes.joinToString { triggerOne(it) }
        }
    }

    private fun triggerOne(code: String): String = context.getString(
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
            "Submitting" -> R.string.help_phase_submitting
            "Submitted" -> R.string.help_phase_submitted
            "Sent" -> R.string.help_phase_sent
            "Delivered" -> R.string.help_phase_delivered
            "Failed" -> R.string.help_phase_failed
            "Partial" -> R.string.help_phase_partial
            "Unknown" -> R.string.help_phase_unknown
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
            "Off" -> R.string.help_phase_off
            "Waiting for settings" -> R.string.help_phase_waiting_settings
            else -> R.string.help_status_check_phone
        },
    )

    /** True when the typed wire status code means SMS help did not go through and calling directly may help. */
    fun shouldOfferDialer(statusCode: String): Boolean = statusCode in DIALER_CODES

    /** Clears emergency event history and active countdowns while keeping guide onboarding flags. */
    @Synchronized
    fun clearHistory() {
        onStopGps("")
        notifications.cancel(NOTICE_ID)
        val edit = prefs.edit()
            .remove(KEY_ID)
            .remove(KEY_DUE)
            .remove(KEY_REPLY)
            .remove(KEY_STATUS)
            .remove(KEY_SUBMITTED)
        for (key in prefs.all.keys) {
            if (key.startsWith(PREFIX_RESULT) || key.startsWith(PREFIX_RANK) || key.startsWith(PREFIX_RECEIVED)) {
                edit.remove(key)
            }
        }
        edit.apply()
    }

    @Synchronized
    fun clear() {
        onStopGps("")
        notifications.cancel(NOTICE_ID)
        prefs.edit().clear().apply()
    }

    companion object {
        const val HELP_PATH = Protocol.HELP
        const val HELP_ACTIVITY_CLASS = "com.heartline.wear.ui.help.HelpActivity"
        const val PREFS_NAME = "help"
        const val KEY_GUIDE = "guide"
        const val KEY_LEARNED = "learned"
        const val KEY_ID = "id"
        const val KEY_DUE = "due"
        const val KEY_REPLY = "reply"
        const val KEY_STATUS = "status"
        const val KEY_SUBMITTED = "submitted"
        const val EXTRA_CANCEL_ID = "cancelId"
        const val NOTICE_ID = 7198
        const val PREFIX_RESULT = "result:"
        const val PREFIX_RANK = "rank:"
        const val PREFIX_RECEIVED = "received:"
        private const val STALE_RESULT_MS = 86_400_000L
        private const val CHANNEL_ID = "help"
        private const val PRACTICE_PREFIX = "practice-"
        private val STOP_GPS_CODES = setOf(
            "Cancelled",
            "Expired",
            "Failed",
            "Unavailable",
            "Replaced by SOS",
            "Confirm on phone",
            "Too late",
            "Practice complete",
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Already requested",
            "Off",
        )
        private val DIALER_CODES = setOf(
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Confirm on phone",
            "Unavailable",
            "Check delivery",
            "Expired",
            "Failed",
            "Partial",
            "Unknown",
            "Off",
            "Waiting for settings",
        )
        private val TERMINAL_CODES = setOf(
            "Delivered",
            "Cancelled",
            "Failed",
            "Practice complete",
            "Expired",
            "Replaced by SOS",
            "Too late",
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Already requested",
            "Confirm on phone",
            "Off",
        )
        private val FINAL_RECEIPT_CODES = setOf(
            "Delivered",
            "Failed",
            "Cancelled",
            "Expired",
            "Replaced by SOS",
            "Too late",
            "Practice complete",
            "Review contacts",
            "Finish setup",
            "No active contacts",
            "Already requested",
            "Confirm on phone",
            "Off",
        )
    }
}
