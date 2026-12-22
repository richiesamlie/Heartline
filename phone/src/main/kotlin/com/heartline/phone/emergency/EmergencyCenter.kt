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
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.data.EmergencyRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.sync.SyncTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Single owner of countdown deadlines, cancellation, receipt reconciliation, and carrier SMS
 * submissions on the phone. Communicates typed status/trigger codes to the watch so each device
 * renders copy in its own locale.
 */
class EmergencyCenter(
    private val app: Context,
    private val repository: EmergencyRepository,
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val transport: SyncTransport,
    private val scope: CoroutineScope,
    private val overlay: CountdownOverlay = CountdownOverlay.NOOP,
    private val readProtection: suspend (ByteArray?) -> Protection = Vault::open,
) {
    data class Practice(val id: String, val due: Long)

    private val lock = Mutex()
    private val alarms get() = app.getSystemService(AlarmManager::class.java)
    private var fix: Pair<String, Point>? = null
    private val currentPractice = MutableStateFlow<Practice?>(null)

    val history: Flow<List<EmergencyEpisode>> = repository.history()
    val receipts: Flow<List<EmergencyReceipt>> = repository.receipts()
    val shortcut: Flow<Boolean> = settings.emergencyShortcut
    val practice: StateFlow<Practice?> = currentPractice

    fun setOverlayReviewing(reviewing: Boolean) {
        overlay.reviewing = reviewing
    }

    suspend fun config(): Protection = withContext(Dispatchers.IO) {
        try {
            readProtection(repository.loadDirectory())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            HLog.w("Heartline/Emergency", "Contacts read failed: ${error.javaClass.simpleName}")
            throw error
        }
    }

    suspend fun event(id: String): EmergencyEpisode? = repository.event(id)

    private suspend fun authorized(): Boolean = settings.termsAccepted.first() && settings.onboarded.first()

    suspend fun setShortcut(show: Boolean) = settings.showEmergencyShortcut(show)

    suspend fun recordDelivery(eventId: String, personId: String, part: Int, status: String) =
        repository.recordResult(eventId, personId, part, status)

    suspend fun readiness(p: Protection, setup: Boolean = false): EmergencyReadiness = when {
        p.contacts.isEmpty() -> EmergencyReadiness.NOT_SET_UP
        !p.ready -> EmergencyReadiness.OFF
        !setup && !authorized() -> EmergencyReadiness.FINISH_SETUP
        p.direct && BuildConfig.DIRECT_SMS && !app.allowed(Manifest.permission.SEND_SMS) ->
            EmergencyReadiness.ACTION_REQUIRED_SMS
        p.direct && BuildConfig.DIRECT_SMS && defaultSim() != p.sim ->
            EmergencyReadiness.ACTION_REQUIRED_SIM
        p.direct && BuildConfig.DIRECT_SMS && !app.direct(p) ->
            EmergencyReadiness.ACTION_REQUIRED_SMS_UNAVAILABLE
        p.triggers.isNotEmpty() && !app.alertable() ->
            EmergencyReadiness.ACTION_REQUIRED_NOTIFICATIONS
        p.triggers.isEmpty() -> EmergencyReadiness.MANUAL_SOS
        !p.direct || !BuildConfig.DIRECT_SMS -> EmergencyReadiness.CONFIRM_EACH
        !app.automatic(p) -> EmergencyReadiness.ACTION_REQUIRED_ALARMS
        setup -> EmergencyReadiness.CONFIGURED_FINISH_SETUP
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
            require(current == null || readProtection(current).revision == next.revision)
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
        scope.launch {
            lock.withLock {
                if (repository.pending() != null || practice.value != null) return@launch
                val session = Practice("practice-" + UUID.randomUUID(), SystemClock.elapsedRealtime() + COUNTDOWN_MS)
                currentPractice.value = session
                watch("start|${session.id}|${System.currentTimeMillis() + COUNTDOWN_MS}|PRACTICE")
                overlay.show(session.id, session.due, true) { finishPractice(session.id) }
                scope.launch {
                    delay(COUNTDOWN_MS)
                    finishPractice(session.id)
                }
            }
        }
    }

    fun finishPractice(id: String? = null) {
        val session = practice.value ?: return
        if (id != null && id != session.id) return
        if (!currentPractice.compareAndSet(session, null)) return
        overlay.hide(session.id)
        watch("end|${session.id}|${EmergencyPhase.PRACTICE_COMPLETE}")
    }

    private fun showCountdown(e: EmergencyEpisode) {
        overlay.show(e.id, e.due, false) { scope.launch { cancel(e.id) } }
    }

    private suspend fun stop(e: EmergencyEpisode, status: String) {
        repository.update(e.copy(phase = status))
        overlay.hide(e.id)
        // The persisted transition disarms the receiver even if Android refuses cleanup.
        runCatching { alarms.cancel(app.emergencyCommand("expire", e.id)) }
        runCatching { app.getSystemService(NotificationManager::class.java).cancel(EMERGENCY_NOTICE_ID) }
        fix = null
        HLog.i("Heartline/Emergency", "Countdown ended: $status")
        if (status != EmergencyPhase.SUBMITTING) publish(e.copy(phase = status))
    }

    private fun publish(e: EmergencyEpisode) {
        if (e.phase == EmergencyPhase.DETECTED || e.phase == EmergencyPhase.CHECKING || e.phase == EmergencyPhase.SUBMITTING) return
        val order = when (e.phase) {
            EmergencyPhase.SUBMITTED, EmergencyPhase.UNKNOWN, EmergencyPhase.CHECK_DELIVERY -> 2
            EmergencyPhase.PARTIAL -> 3
            EmergencyPhase.SENT, EmergencyPhase.FAILED -> 4
            else -> 5
        }
        val status = if (e.phase == EmergencyPhase.MANUAL_ONLY) EmergencyPhase.CONFIRM_ON_PHONE else e.phase
        watch("end|${e.id}|$status|$order")
    }

    private suspend fun manualFallback(e: EmergencyEpisode, reason: String) {
        stop(e, EmergencyPhase.MANUAL_ONLY)
        HLog.w("Heartline/Emergency", "Automatic dispatch stopped: $reason")
        if (app.alertable()) {
            runCatching {
                app.notifyHelp(
                    e,
                    app.getString(R.string.emergency_notify_auto_unavailable_title),
                    app.getString(R.string.emergency_notify_auto_unavailable_body),
                )
            }
        }
    }

    suspend fun cancel(id: String) = lock.withLock {
        val e = repository.pending()
        if (e?.id == id) {
            stop(e, EmergencyPhase.CANCELLED)
            HLog.i("Heartline/Help", "countdown cancelled")
        } else {
            repository.event(id)?.let(::publish) ?: watch("end|$id|${EmergencyPhase.TOO_LATE}")
        }
    }

    suspend fun erase(reset: Boolean) = lock.withLock {
        finishPractice()
        repository.pending()?.let { stop(it, EmergencyPhase.CANCELLED) }
        repository.clearAll()
        if (reset) {
            app.getSharedPreferences(OVERLAY_PREFS, 0).edit().clear().apply()
            repository.resetDirectory()
            watch("guide|setup|off")
            runCatching { Vault.erase() }
            app.getSharedPreferences("introduction", 0).edit().clear().apply()
        }
    }

    suspend fun removeReading(id: String) = lock.withLock {
        repository.removeReadingFromEpisodes(id)?.let { stop(it, EmergencyPhase.CANCELLED) }
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun schedule(e: EmergencyEpisode) {
        alarms.setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            e.due,
            app.emergencyCommand("expire", e.id),
        )
        showCountdown(e)
        announce(e)
        // A live process can also finish the countdown. Both paths re-check the same locked row.
        scope.launch {
            delay((e.due - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            try {
                expire(e.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                HLog.w("Heartline/Emergency", "Live deadline failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun announce(e: EmergencyEpisode) {
        val end = System.currentTimeMillis() + e.due - SystemClock.elapsedRealtime()
        watch("start|${e.id}|$end|${e.signals.joinToString(",") { it.kind.name }}")
    }

    suspend fun recover() = lock.withLock {
        repository.pruneBefore(System.currentTimeMillis() - RETENTION_MS)
        val e = repository.pending()
        if (e != null) {
            val p = runCatching { config() }.getOrNull()
            val left = e.due - SystemClock.elapsedRealtime()
            when {
                p == null || !e.eligible(p, app.boot()) || !app.automatic(p) || !authorized() ||
                    left !in -LATE_GRACE_MS..COUNTDOWN_MS -> manualFallback(e, "recovery checks")
                left <= 0L -> expireLocked(e.id, false)
                else -> try {
                    app.notifyHelp(
                        e,
                        app.getString(R.string.emergency_notify_public_title),
                        app.getString(R.string.emergency_notify_countdown_body),
                        countdown = true,
                    )
                    schedule(e)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    manualFallback(e, "alarm unavailable")
                }
            }
        }
        for (item in repository.unfinished()) {
            if (item.phase == EmergencyPhase.SUBMITTING) {
                // Never replay a carrier handoff whose outcome is uncertain.
                val unknown = item.copy(phase = EmergencyPhase.UNKNOWN)
                repository.update(unknown)
                publish(unknown)
            } else {
                val p = runCatching { config() }.getOrNull()
                if (
                    p != null &&
                    item.eligible(p, app.boot()) &&
                    authorized() &&
                    System.currentTimeMillis() - item.at in 0L..ALERT_MAX_AGE_MS
                ) {
                    val detected = item.copy(phase = EmergencyPhase.DETECTED)
                    repository.update(detected)
                    begin(detected, p)
                } else {
                    repository.update(item.copy(phase = EmergencyPhase.EXPIRED))
                }
            }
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

    /** The alert and its durable dispatch intent commit together, including on a watch resend. */
    suspend fun store(alert: HealthAlert, insertAlert: suspend () -> Long): Long {
        val signal = alert.signal(System.currentTimeMillis())
        if (signal == null || alert.id.startsWith("practice-") || '|' in alert.id) return insertAlert()
        return lock.withLock {
            val p = try {
                config()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (p == null || !p.ready || signal.kind !in p.triggers || !authorized()) {
                return@withLock insertAlert()
            }
            val item = episode(alert.id, alert.atMs, signal, p, EmergencyPhase.DETECTED, EmergencyOrigin.HEALTH_ALERT)
            val (result, shouldBegin) = repository.insertAlertWithEpisode(insertAlert, item)
            if (shouldBegin) begin(item, p)
            result
        }
    }

    private suspend fun begin(item: EpisodeWithSignal, p: Protection) {
        val signal = item.signals.first()
        val pending = repository.pending()
        if (pending != null && pending.due <= SystemClock.elapsedRealtime()) expireLocked(pending.id, false)
        val recent = repository.recent(System.currentTimeMillis() - DEDUP_WINDOW_MS)
        if (recent.any { it.blocks(signal.kind) }) {
            repository.discard(item.id)
            return
        }
        val current = repository.pending()
        if (current != null && current.eligible(p, app.boot())) {
            val merged = current.copy(signals = (current.signals + signal).distinctBy { it.kind })
            repository.mergePendingSignal(merged, item.id)
            runCatching {
                app.notifyHelp(
                    merged,
                    app.getString(R.string.emergency_notify_public_title),
                    merged.signals.joinToString { triggerLabel(it.kind) },
                    countdown = true,
                )
            }
            announce(merged)
            return
        }
        if (current != null) stop(current, EmergencyPhase.EXPIRED)
        finishPractice()
        val e = item.copy(phase = EmergencyPhase.CHECKING)
        repository.update(e)
        if (!app.automatic(p)) {
            manualFallback(e, "manual confirmation needed")
            return
        }
        try {
            app.notifyHelp(
                e,
                triggerLabel(signal.kind),
                app.getString(R.string.emergency_notify_countdown_body),
                countdown = true,
            )
            val notices = app.getSystemService(NotificationManager::class.java)
            val posted = withTimeoutOrNull(1_500L) {
                while (
                    notices.activeNotifications.none {
                        it.id == EMERGENCY_NOTICE_ID &&
                            it.notification.channelId == EMERGENCY_CHANNEL &&
                            it.isOngoing
                    }
                ) {
                    delay(50L)
                }
                true
            }
            if (posted != true) {
                manualFallback(e, "notification or alarm unavailable")
                return
            }
            val confirmed = e.copy(phase = EmergencyPhase.COUNTDOWN, due = SystemClock.elapsedRealtime() + COUNTDOWN_MS)
            repository.update(confirmed)
            app.notifyHelp(
                confirmed,
                triggerLabel(signal.kind),
                app.getString(R.string.emergency_notify_countdown_body),
                countdown = true,
            )
            schedule(confirmed)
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            manualFallback(e, "notification or alarm unavailable")
        }
    }

    suspend fun expire(id: String, early: Boolean = false) = lock.withLock { expireLocked(id, early) }

    private suspend fun expireLocked(id: String, early: Boolean) {
        val e = repository.pending()?.takeIf { it.id == id } ?: return
        val p = runCatching { config() }.getOrNull()
        if (
            p == null ||
            !e.eligible(p, app.boot()) ||
            !app.automatic(p) ||
            !authorized() ||
            !validDeadline(e.boot, app.boot(), e.due - SystemClock.elapsedRealtime(), early)
        ) {
            manualFallback(e, "deadline or permissions")
            return
        }
        val point = fix?.takeIf {
            it.first == id &&
                System.currentTimeMillis() - it.second.at in 0L..300_000L &&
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
            if (repository.pending() == null && app.alertable()) {
                app.notifyHelp(
                    e,
                    app.getString(R.string.emergency_phase_confirm_on_phone),
                    app.getString(R.string.emergency_notify_confirm_body),
                )
            }
            return@withLock EmergencyPhase.CONFIRM_ON_PHONE
        }
        if (signal == Trigger.SOS) {
            finishPractice()
            repository.pending()?.let { stop(it, EmergencyPhase.REPLACED_BY_SOS) }
        }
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
        val expected = people.map { EmergencyReceipt(e.id, it.id, -1, DeliveryState.UNKNOWN) }
        if (repository.claim(expected).any { it == -1L }) return EmergencyPhase.ALREADY_REQUESTED
        for (person in people) {
            var handingOff = false
            runCatching {
                if (!app.direct(p)) return@runCatching
                val sms = app.sms(p.sim)
                val parts = sms.divideMessage(text(e, p, person, point))
                val rows = parts.indices.map { EmergencyReceipt(e.id, person.id, it, DeliveryState.UNKNOWN) }
                if (rows.isEmpty()) return@runCatching
                check(repository.claimPartsReplacingPlaceholder(e.id, person.id, rows))
                val sent = ArrayList(parts.indices.map { app.emergencyCommand("sent", e.id, person.id, it) })
                val delivered = ArrayList(parts.indices.map { app.emergencyCommand("delivery", e.id, person.id, it) })
                if (!app.direct(p)) return@runCatching
                if (
                    e.origin == EmergencyOrigin.HEALTH_ALERT &&
                    (
                        !app.automatic(p) ||
                            !authorized() ||
                            !validDeadline(e.boot, app.boot(), e.due - SystemClock.elapsedRealtime(), true)
                        )
                ) {
                    return@runCatching
                }
                handingOff = true
                sms.sendMultipartTextMessage(person.number, null, parts, sent, delivered)
                count++
                repository.updateParts(e.id, person.id, DeliveryState.SUBMITTED)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                HLog.w("Heartline/Emergency", "SMS submission failed: ${err.javaClass.simpleName}")
            }
            if (!handingOff) repository.updateParts(e.id, person.id, DeliveryState.FAILED)
        }
        val result = deliveryState(repository.parts(e.id))
        HLog.i("Heartline/Emergency", "Handoff: $result, submitted=$count of ${people.size}")
        val next = e.copy(phase = result)
        repository.update(next)
        publish(next)
        if (repository.pending() == null && app.alertable()) {
            runCatching {
                app.notifyHelp(
                    e,
                    app.getString(deliveryPhaseTitleRes(result)),
                    app.getString(R.string.emergency_notify_submitted_body, count, people.size),
                )
            }
        }
        return result
    }

    private fun deliveryPhaseTitleRes(phase: String): Int = when (phase) {
        EmergencyPhase.SUBMITTED -> R.string.emergency_phase_submitted
        EmergencyPhase.SENT -> R.string.emergency_phase_sent
        EmergencyPhase.DELIVERED -> R.string.emergency_phase_delivered
        EmergencyPhase.FAILED -> R.string.emergency_phase_failed
        EmergencyPhase.PARTIAL -> R.string.emergency_phase_partial
        EmergencyPhase.UNKNOWN -> R.string.emergency_phase_unknown
        else -> R.string.emergency_phase_check_delivery
    }

    suspend fun receipt(id: String, person: String, index: Int, state: String) = lock.withLock {
        if (index < 0) return@withLock
        val updated = repository.recordReceiptAndUpdatePhase(id, person, index, state, ::deliveryState)
            ?: return@withLock
        publish(updated)
        if (
            updated.phase in setOf(EmergencyPhase.FAILED, EmergencyPhase.PARTIAL) &&
            repository.pending() == null &&
            app.alertable()
        ) {
            app.notifyHelp(
                updated,
                app.getString(R.string.emergency_notify_check_title),
                app.getString(R.string.emergency_notify_check_body),
            )
        }
    }

    suspend fun command(command: String) {
        try {
            processCommand(command)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            HLog.w("Heartline/Emergency", "Watch request failed: ${error.javaClass.simpleName}")
            val id = command.split('|').getOrNull(1) ?: return
            if (id.isNotBlank()) watch("end|$id|${EmergencyPhase.UNAVAILABLE}")
        }
    }

    private suspend fun processCommand(command: String) {
        val args = command.split('|')
        val id = args.getOrNull(1) ?: return
        if (id.startsWith("practice-")) {
            if (practice.value != null) {
                finishPractice(id)
            } else {
                watch("end|$id|${EmergencyPhase.PRACTICE_COMPLETE}|5")
            }
            return
        }
        when (args.first()) {
            "status" -> repository.event(id)?.let {
                when (it.phase) {
                    EmergencyPhase.COUNTDOWN -> announce(it)
                    EmergencyPhase.SUBMITTING -> watch("end|${it.id}|${EmergencyPhase.SUBMITTING}|1")
                    else -> publish(it)
                }
            } ?: watch("end|$id|${EmergencyPhase.UNAVAILABLE}|0")
            "cancel" -> cancel(id)
            "now" -> {
                expire(id, true)
                val current = repository.event(id)
                when {
                    current == null -> watch("end|$id|${EmergencyPhase.TOO_LATE}|5")
                    current.phase == EmergencyPhase.SUBMITTING -> watch("end|${current.id}|${EmergencyPhase.SUBMITTING}|1")
                    current.phase != EmergencyPhase.COUNTDOWN -> publish(current)
                }
            }
            "sos" -> {
                if (runCatching { UUID.fromString(id) }.isFailure) return
                val sentAt = args.getOrNull(2)?.toLongOrNull() ?: return
                if (System.currentTimeMillis() - sentAt !in -10_000L..30_000L) {
                    watch("end|$id|${EmergencyPhase.EXPIRED}|5")
                    return
                }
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
                repository.event(id)?.let(::publish) ?: watch("end|$id|$status")
            }
        }
    }

    companion object {
        const val HELP_PATH = "/hl/v1/help"
        private const val COUNTDOWN_MS = 60_000L
        private const val LATE_GRACE_MS = 30_000L
        private const val ALERT_MAX_AGE_MS = 120_000L
        private const val DEDUP_WINDOW_MS = 1_800_000L
        private const val RETENTION_MS = 30L * 86_400_000L
    }
}

private typealias EpisodeWithSignal = EmergencyEpisode
