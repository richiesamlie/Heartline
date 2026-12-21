// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.heartline.datalayer.DataLayerTransport
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.data.EmergencyRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.shared.hr.HealthAlert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Single owner of countdown deadlines, cancellation, and carrier SMS submissions on the phone.
 * Communicates typed status/trigger codes to the watch so each device renders copy in its own locale.
 */
class EmergencyCenter(
    private val app: Context,
    private val repository: EmergencyRepository,
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val transport: DataLayerTransport,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val alarms get() = app.getSystemService(AlarmManager::class.java)
    private var fix: Pair<String, Point>? = null

    val history: Flow<List<EmergencyEpisode>> = repository.history()
    val receipts: Flow<List<EmergencyReceipt>> = repository.receipts()
    val shortcut: Flow<Boolean> = settings.emergencyShortcut
    val practice = MutableStateFlow<String?>(null)

    suspend fun config(): Protection = withContext(Dispatchers.IO) { Vault.open(repository.loadDirectory()) }

    private suspend fun authorized(): Boolean = settings.termsAccepted.first() && settings.onboarded.first()

    suspend fun setShortcut(show: Boolean) = settings.showEmergencyShortcut(show)

    suspend fun recordDelivery(eventId: String, personId: String, part: Int, status: String) =
        repository.recordResult(eventId, personId, part, status)

    suspend fun readiness(p: Protection): EmergencyReadiness = when {
        p.contacts.isEmpty() -> EmergencyReadiness.NOT_SET_UP
        !p.ready -> EmergencyReadiness.OFF
        !authorized() -> EmergencyReadiness.FINISH_SETUP
        p.direct && BuildConfig.DIRECT_SMS && !app.direct(p) -> EmergencyReadiness.ACTION_REQUIRED
        p.triggers.isNotEmpty() && !app.alertable() -> EmergencyReadiness.ACTION_REQUIRED
        p.triggers.isEmpty() -> EmergencyReadiness.MANUAL_SOS
        !p.direct || !BuildConfig.DIRECT_SMS -> EmergencyReadiness.CONFIRM_EACH
        !app.automatic(p) -> EmergencyReadiness.ACTION_REQUIRED
        else -> EmergencyReadiness.AUTOMATIC_READY
    }

    suspend fun save(next: Protection): Protection = withContext(Dispatchers.IO) {
        lock.withLock {
            require(
                next.contacts.size <= 3 &&
                    next.contacts.distinctBy { it.number }.size == next.contacts.size,
            )
            val p = next.copy(
                revision = UUID.randomUUID().toString(),
                enabled = next.enabled && next.active.isNotEmpty(),
            )
            val current = repository.loadDirectory()
            require(current == null || Vault.open(current).revision == next.revision)
            check(repository.pending() == null) { app.getString(R.string.emergency_error_resolve_pending) }
            repository.saveDirectory(Vault.seal(p))
            watch(if (p.ready) "guide|setup|on" else "guide|setup|off")
            HLog.i("Heartline/Help", "saved contacts count=${p.contacts.size} active=${p.active.size} ready=${p.ready}")
            p
        }
    }

    private fun watch(text: String) {
        scope.launch { runCatching { transport.send(HELP_PATH, text.encodeToByteArray()) } }
    }

    fun rehearse() {
        val token = "practice-" + UUID.randomUUID().toString()
        practice.value = token
        watch("start|$token|${System.currentTimeMillis() + COUNTDOWN_MS}|PRACTICE")
    }

    fun finishPractice() {
        val token = practice.value ?: return
        practice.value = null
        watch("end|$token|${EmergencyPhase.PRACTICE_COMPLETE}")
    }

    private suspend fun stop(e: EmergencyEpisode, status: String) {
        repository.update(e.copy(phase = status))
        alarms.cancel(app.emergencyCommand("expire", e.id))
        app.getSystemService(NotificationManager::class.java).cancel(EMERGENCY_NOTICE_ID)
        fix = null
        watch("end|${e.id}|$status")
    }

    suspend fun cancel(id: String) = lock.withLock {
        val e = repository.pending()
        if (e?.id == id) {
            stop(e, EmergencyPhase.CANCELLED)
            HLog.i("Heartline/Help", "countdown cancelled")
        } else {
            watch("end|$id|${EmergencyPhase.TOO_LATE}")
        }
    }

    suspend fun erase(reset: Boolean) = lock.withLock {
        finishPractice()
        repository.pending()?.let { stop(it, EmergencyPhase.CANCELLED) }
        repository.clearAll()
        if (reset) {
            repository.resetDirectory()
            watch("guide|setup|off")
            runCatching { Vault.erase() }
            app.getSharedPreferences("introduction", 0).edit().clear().apply()
        }
    }

    suspend fun removeReading(id: String) = lock.withLock {
        repository.pending()
            ?.takeIf { e -> e.signals.any { it.record == id } }
            ?.let { stop(it, EmergencyPhase.CANCELLED) }
    }

    suspend fun recover() = lock.withLock {
        repository.pruneBefore(System.currentTimeMillis() - RETENTION_MS)
        val e = repository.pending() ?: return@withLock
        if (e.boot != app.boot() || SystemClock.elapsedRealtime() > e.due + GRACE_MS || !app.exact()) {
            stop(e, EmergencyPhase.EXPIRED)
        }
    }

    private fun episode(
        id: String,
        at: Long,
        signal: Signal,
        p: Protection,
        phase: String,
        from: String,
    ) = EmergencyEpisode(
        id = id,
        at = at,
        signals = listOf(signal),
        phase = phase,
        revision = p.revision,
        due = SystemClock.elapsedRealtime() + COUNTDOWN_MS,
        boot = app.boot(),
        origin = from,
    )

    private fun triggerLabel(kind: Trigger): String = app.getString(
        when (kind) {
            Trigger.HIGH -> R.string.emergency_trigger_high
            Trigger.LOW -> R.string.emergency_trigger_low
            Trigger.OXYGEN -> R.string.emergency_trigger_oxygen
            Trigger.PRESSURE -> R.string.emergency_trigger_pressure
            Trigger.SOS -> R.string.emergency_trigger_sos
            Trigger.SAFE -> R.string.emergency_trigger_safe
            Trigger.TEST -> R.string.emergency_trigger_test
        },
    )

    @SuppressLint("ScheduleExactAlarm")
    suspend fun observe(alert: HealthAlert) {
        val now = System.currentTimeMillis()
        val signal = alert.signal(now) ?: return
        if (alert.id.startsWith("practice-") || alert.id.contains('|')) return
        runCatching {
            lock.withLock {
                val p = config()
                if (!p.ready || signal.kind !in p.triggers || !authorized()) return
                val recent = repository.recent(now - DEDUP_WINDOW_MS)
                if (recent.any { e -> e.signals.any { it.kind == signal.kind } }) return
                val pending = repository.pending()
                if (pending != null && pending.due > SystemClock.elapsedRealtime() && pending.boot == app.boot()) {
                    repository.update(pending.copy(signals = pending.signals + signal))
                    return
                }
                if (pending != null) stop(pending, EmergencyPhase.EXPIRED)
                val auto = app.automatic(p)
                val e = episode(
                    alert.id,
                    alert.atMs,
                    signal,
                    p,
                    if (auto) EmergencyPhase.COUNTDOWN else EmergencyPhase.MANUAL_ONLY,
                    EmergencyOrigin.HEALTH_ALERT,
                )
                if (repository.insert(e) == -1L) return
                if (!auto) {
                    if (app.alertable()) {
                        app.notifyHelp(e, triggerLabel(signal.kind), app.getString(R.string.emergency_notify_manual_body))
                    }
                    return
                }
                try {
                    finishPractice()
                    app.notifyHelp(
                        e,
                        triggerLabel(signal.kind),
                        app.getString(R.string.emergency_notify_countdown_body),
                        countdown = true,
                    )
                    val notices = app.getSystemService(NotificationManager::class.java)
                    val posted = withTimeoutOrNull(1_500) {
                        while (
                            notices.activeNotifications.none {
                                it.id == EMERGENCY_NOTICE_ID &&
                                    it.notification.channelId == EMERGENCY_CHANNEL &&
                                    it.isOngoing
                            }
                        ) {
                            delay(50)
                        }
                        true
                    }
                    if (posted != true) {
                        stop(e, EmergencyPhase.UNAVAILABLE)
                        return
                    }
                    val confirmed = e.copy(due = SystemClock.elapsedRealtime() + COUNTDOWN_MS)
                    repository.update(confirmed)
                    app.notifyHelp(
                        confirmed,
                        triggerLabel(signal.kind),
                        app.getString(R.string.emergency_notify_countdown_body),
                        countdown = true,
                    )
                    alarms.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        confirmed.due,
                        app.emergencyCommand("expire", e.id),
                    )
                    watch("start|${e.id}|${System.currentTimeMillis() + COUNTDOWN_MS}|${signal.kind.name}")
                    if (
                        p.backgroundLocation &&
                        p.active.any { (it.fields ?: p.defaults).needsLocation } &&
                        (Build.VERSION.SDK_INT < 29 || app.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                    ) {
                        scope.launch {
                            val point = app.position() ?: return@launch
                            lock.withLock { if (repository.pending()?.id == e.id) fix = e.id to point }
                        }
                    }
                } catch (err: Exception) {
                    HLog.w("Heartline/Help", "failed to arm countdown", err)
                    stop(e, EmergencyPhase.UNAVAILABLE)
                }
            }
        }.onFailure { err ->
            HLog.w("Heartline/Help", "observe alert failed", err)
        }
    }

    suspend fun expire(id: String, early: Boolean = false) = lock.withLock {
        val e = repository.pending()?.takeIf { it.id == id } ?: return@withLock
        val p = runCatching { config() }.getOrNull()
        val elapsed = SystemClock.elapsedRealtime() - e.due
        if (
            !validDeadline(e.boot, app.boot(), -elapsed, early) ||
            p == null ||
            !p.ready ||
            !app.direct(p) ||
            p.revision != e.revision ||
            !app.alertable() ||
            !authorized() ||
            !app.exact()
        ) {
            stop(e, EmergencyPhase.EXPIRED)
            return@withLock
        }
        val point = fix?.takeIf {
            it.first == id &&
                System.currentTimeMillis() - it.second.at in 0..300_000 &&
                app.allowed(Manifest.permission.ACCESS_COARSE_LOCATION) &&
                (Build.VERSION.SDK_INT < 29 || app.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }?.second
        stop(e, EmergencyPhase.SUBMITTING)
        deliver(e, p, p.active, point)
    }

    suspend fun text(e: EmergencyEpisode, p: Protection, contact: Contact, point: Point?): String {
        val profile = profiles.profile.first()
        return formatEmergencyMessage(
            copy = app.resolveSmsCopy(contact.smsLanguage),
            contact = contact,
            defaults = p.defaults,
            signals = e.signals,
            at = e.at,
            name = profile?.preferredName.orEmpty(),
            age = profile?.age(),
            point = point,
        )
    }

    suspend fun manual(
        p: Protection,
        signal: Trigger,
        recipients: Set<String>,
        point: Point?,
        id: String = UUID.randomUUID().toString(),
        from: String = EmergencyOrigin.PHONE,
    ): String = lock.withLock {
        if (!p.ready || config().revision != p.revision || !settings.termsAccepted.first()) {
            return@withLock EmergencyPhase.REVIEW_CONTACTS
        }
        if (signal != Trigger.TEST && !settings.onboarded.first()) {
            return@withLock EmergencyPhase.FINISH_SETUP
        }
        val people = p.active.filter { it.id in recipients }
        if (people.isEmpty()) return@withLock EmergencyPhase.NO_ACTIVE_CONTACTS
        val direct = app.direct(p)
        val e = episode(
            id,
            System.currentTimeMillis(),
            Signal(signal),
            p,
            if (direct) EmergencyPhase.SUBMITTING else EmergencyPhase.MANUAL_ONLY,
            from,
        )
        if (repository.insert(e) == -1L) return@withLock EmergencyPhase.ALREADY_REQUESTED
        if (!direct) {
            if (app.alertable()) {
                app.notifyHelp(
                    e,
                    app.getString(R.string.emergency_phase_confirm_on_phone),
                    app.getString(R.string.emergency_notify_confirm_body),
                )
            }
            return@withLock EmergencyPhase.CONFIRM_ON_PHONE
        }
        if (signal == Trigger.SOS) repository.pending()?.let { stop(it, EmergencyPhase.REPLACED_BY_SOS) }
        deliver(e, p, people, point)
    }

    @SuppressLint("MissingPermission")
    private suspend fun deliver(
        e: EmergencyEpisode,
        p: Protection,
        people: List<Contact>,
        point: Point?,
    ): String {
        var count = 0
        for (person in people) {
            runCatching {
                if (!app.direct(p)) return@runCatching
                val sms = app.sms(p.sim)
                val parts = sms.divideMessage(text(e, p, person, point))
                val rows = parts.indices.map { EmergencyReceipt(e.id, person.id, it, DeliveryState.UNKNOWN) }
                if (rows.isEmpty() || repository.claim(rows).any { it == -1L }) return@runCatching
                val sent = ArrayList(parts.indices.map { app.emergencyCommand("sent", e.id, person.id, it) })
                val delivered = ArrayList(parts.indices.map { app.emergencyCommand("delivery", e.id, person.id, it) })
                sms.sendMultipartTextMessage(person.number, null, parts, sent, delivered)
                count++
            }.onFailure { err ->
                HLog.w("Heartline/Help", "sms send failed", err)
            }
        }
        val result = if (count == people.size) EmergencyPhase.SUBMITTED else EmergencyPhase.CHECK_DELIVERY
        repository.update(e.copy(phase = result))
        HLog.i("Heartline/Help", "submitted $count/${people.size} result=$result")
        if (app.alertable()) {
            val title = app.getString(
                if (result == EmergencyPhase.SUBMITTED) R.string.emergency_phase_submitted else R.string.emergency_phase_check_delivery,
            )
            app.notifyHelp(e, title, app.getString(R.string.emergency_notify_submitted_body, count, people.size))
        }
        return result
    }

    suspend fun command(command: String) {
        val args = command.split('|')
        val id = args.getOrNull(1) ?: return
        if (id.startsWith("practice-")) {
            if (practice.value == id) finishPractice()
            return
        }
        when (args.first()) {
            "cancel" -> cancel(id)
            "now" -> expire(id, true)
            "sos" -> {
                if (runCatching { UUID.fromString(id) }.isFailure) return
                val sentAt = args.getOrNull(2)?.toLongOrNull() ?: return
                if (System.currentTimeMillis() - sentAt !in -2_000L..10_000L) return
                val p = config()
                val point = if (
                    p.ready &&
                    p.backgroundLocation &&
                    p.active.any { (it.fields ?: p.defaults).needsLocation } &&
                    (Build.VERSION.SDK_INT < 29 || app.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                ) {
                    app.position()
                } else {
                    null
                }
                val status = manual(p, Trigger.SOS, p.active.map { it.id }.toSet(), point, id, EmergencyOrigin.WATCH)
                watch("end|$id|$status")
            }
        }
    }

    companion object {
        const val HELP_PATH = "/hl/v1/help"
        private const val COUNTDOWN_MS = 60_000L
        private const val DEDUP_WINDOW_MS = 1_800_000L
        private const val RETENTION_MS = 30L * 86_400_000L
        private const val GRACE_MS = 5_000L
    }
}
