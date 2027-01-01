// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import android.app.NotificationManager
import android.content.Context
import com.heartline.phone.diag.DiagnosticsRepository
import com.heartline.phone.notify.PhoneNotifier
import com.heartline.phone.notify.Reminders
import com.heartline.phone.qs.QuickTilePrefs
import com.heartline.phone.update.UpdateRepository
import com.heartline.phone.widget.WidgetPrefs
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.EraseScope
import com.heartline.shared.sync.Erasure
import com.heartline.shared.sync.PhoneSyncEngine
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Destructive operations outlive the settings screen, including the return to setup after reset. */
class PrivacyManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val queue: ErasureQueue,
    private val records: RecordRepository,
    private val heart: HeartRepository,
    private val bp: BpRepository,
    private val settings: SettingsRepository,
    private val profile: ProfileRepository,
    private val diagnostics: DiagnosticsRepository,
    private val updates: UpdateRepository,
    private val sync: () -> PhoneSyncEngine,
    private val onDeleteEmergencyReading: suspend (String) -> Unit = {},
    private val onEraseEmergency: suspend (Boolean) -> Unit = {},
    private val onClearSleepCache: suspend () -> Unit = {},
    private val onClearPendingAcks: () -> Unit = {},
    private val onCancelWork: (Boolean) -> Unit = {},
    private val onCancelRecordWork: (String) -> Unit = {},
    private val onDeleteHealthConnectRecord: suspend (HealthRecord) -> Unit = {},
    private val onEraseHealthConnect: suspend (Boolean) -> Unit = {},
) {
    enum class State { IDLE, BUSY, CLEARED, FAILED }

    private val mutable = MutableStateFlow(State.IDLE)
    val state = mutable.asStateFlow()
    val pending = queue.pending
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    fun retry() = queue.retry()

    /** Called under the sync engine lock to avoid interleaving with an incoming wave or summary. */
    suspend fun deleteRecord(id: String) = withContext(Dispatchers.IO + NonCancellable) {
        val record = records.get(id) ?: return@withContext
        onCancelRecordWork(id)
        val reading = record.summary as? RecordSummary.BloodPressure
        val request = Erasure(UUID.randomUUID().toString(), EraseScope.RECORD, System.currentTimeMillis(), id, reading?.sessionId)
        if (reading != null) {
            onDeleteEmergencyReading(id)
            bp.deleteReading(id, record.startedAtMs, reading.sessionId)
            heart.deleteReadingAlerts(id)
            notifications.cancel("bp-$id", 0)
            notifications.cancel(LEGACY_BP_SAFETY_ID)
        }
        clearExports()
        queue.remember(request)
        records.delete(id)
        runCatching { onDeleteHealthConnectRecord(record) }.onFailure {
            if (it is CancellationException) throw it
        }
        queue.retry()
    }

    private fun clearExports() {
        for (dir in listOf("reports", "exports")) {
            val target = File(context.cacheDir, dir)
            check(!target.exists() || target.deleteRecursively())
        }
    }

    fun clear(kind: EraseScope) {
        require(kind != EraseScope.RECORD)
        val current = mutable.value
        if (current == State.BUSY || !mutable.compareAndSet(current, State.BUSY)) return
        scope.launch(Dispatchers.IO) {
            try {
                if (kind == EraseScope.LOGS) {
                    diagnostics.deleteLogs()
                } else {
                    sync().eraseHistory { clearHistory(kind) }
                }
                mutable.value = State.CLEARED
            } catch (cancelled: CancellationException) {
                mutable.value = State.FAILED
                throw cancelled
            } catch (_: Exception) {
                mutable.value = State.FAILED
            }
        }
    }

    private suspend fun clearHistory(kind: EraseScope) {
        val request = Erasure(UUID.randomUUID().toString(), kind, System.currentTimeMillis())
        queue.remember(request)
        onCancelWork(kind == EraseScope.RESET)
        onEraseEmergency(kind == EraseScope.RESET)
        val alerts = heart.alerts.first()
        clearExports()
        onClearPendingAcks()
        records.deleteAll()
        bp.deleteAll()
        heart.deleteAll()
        onClearSleepCache()
        settings.clearLimits()
        for (alert in alerts) {
            notifications.cancel(alert.id, 0)
            notifications.cancel(alert.id.hashCode())
        }
        notifications.cancel(LEGACY_BP_SAFETY_ID)
        notifications.cancel(PhoneNotifier.WEEKLY_ID)
        notifications.cancel(PhoneNotifier.DAILY_ID)
        notifications.cancel(PhoneNotifier.CALIBRATION_ID)
        runCatching { onEraseHealthConnect(kind == EraseScope.RESET) }.onFailure {
            if (it is CancellationException) throw it
        }
        if (kind == EraseScope.RESET) {
            diagnostics.clearLocalLogs()
            diagnostics.reset()
            WidgetPrefs.reset(context)
            QuickTilePrefs.reset(context)
            updates.reset()
            File(context.filesDir, "updates").deleteRecursively()
            File(context.cacheDir, "updates").deleteRecursively()
            profile.reset()
            settings.reset(request.resetSettings())
            context.getSharedPreferences("notification_prompt", 0).edit().clear().apply()
            context.getSharedPreferences("access", 0).edit().clear().apply()
            Reminders.sync(context, request.resetSettings().copy(weeklySummary = false, calibrationReminder = false))
            notifications.cancelAll()
        }
        queue.retry()
    }

    private companion object {
        const val LEGACY_BP_SAFETY_ID = 7_004
    }
}
