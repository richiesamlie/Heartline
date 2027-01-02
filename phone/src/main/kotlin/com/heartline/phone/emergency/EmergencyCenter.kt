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
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.SyncTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val sendWatchGpsRequest: (peer: String, payload: ByteArray, onFailure: () -> Unit) -> Unit = { peer, payload, onFailure ->
        runCatching {
            com.google.android.gms.wearable.Wearable.getMessageClient(app)
                .sendMessage(peer, WATCH_GPS_REQUEST_PATH, payload)
                .addOnFailureListener { onFailure() }
        }.onFailure { onFailure() }
    },
) {
    data class Practice(val id: String, val due: Long)

    private data class WatchSession(val id: String, val peer: String, val until: Long, val point: Point? = null)

    private val lock = Mutex()
    private val alarms get() = app.getSystemService(AlarmManager::class.java)
    private var sampling: Job? = null
    private var refinement: Job? = null
    @Volatile private var activeCountdownId: String? = null
    @Volatile private var fix: Pair<String, Point>? = null
    @Volatile private var watchSession: WatchSession? = null
    private val activeRetries = mutableSetOf<String>()
    internal val locationStatus = MutableStateFlow<EmergencyLocationStatus?>(null)
    internal val gps = EmergencyLocationEngine(app)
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

    private suspend fun configOrNull(): Protection? = try {
        config()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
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
            repository.saveDirectoryAndVerify(Vault.seal(p)) { stored ->
                check(readProtection(stored) == p)
            }
            refinement?.cancel()
            clearWatchSession()
            watch(if (p.ready) "guide|setup|on" else "guide|setup|off")
            HLog.i("Heartline/Emergency", "Contacts verified after save: active=${p.active.size}")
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
        synchronized(this) {
            sampling?.cancel()
            sampling = null
            activeCountdownId = null
            fix = null
            locationStatus.value = null
        }
        if (status != EmergencyPhase.SUBMITTING) clearWatchSession()
        HLog.i("Heartline/Emergency", "Countdown ended: $status")
        if (status != EmergencyPhase.SUBMITTING) publish(e.copy(phase = status))
    }

    private fun publish(e: EmergencyEpisode) {
        if (
            e.phase == EmergencyPhase.DETECTED ||
            e.phase == EmergencyPhase.CHECKING ||
            e.phase == EmergencyPhase.SUBMITTING ||
            e.phase == EmergencyPhase.WAITING_FOR_SETTINGS
        ) {
            return
        }
        val order = when (e.phase) {
            EmergencyPhase.SUBMITTED, EmergencyPhase.UNKNOWN, EmergencyPhase.CHECK_DELIVERY -> 2
            EmergencyPhase.SENT -> 3
            EmergencyPhase.PARTIAL -> 4
            EmergencyPhase.FAILED -> 5
            else -> 6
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

    suspend fun cancel(id: String) = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
        lock.withLock {
            val e = repository.pending()
            if (e?.id == id) {
                stop(e, EmergencyPhase.CANCELLED)
                HLog.i("Heartline/Help", "countdown cancelled")
            } else {
                repository.event(id)?.let(::publish) ?: watch("end|$id|${EmergencyPhase.TOO_LATE}")
            }
        }
    }

    suspend fun erase(reset: Boolean) = lock.withLock {
        refinement?.cancel()
        clearWatchSession()
        finishPractice()
        repository.pending()?.let { stop(it, EmergencyPhase.CANCELLED) }
        synchronized(this) {
            sampling?.cancel()
            sampling = null
            activeCountdownId = null
            fix = null
            locationStatus.value = null
        }
        runCatching { app.getSystemService(NotificationManager::class.java).cancel(EMERGENCY_NOTICE_ID) }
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
            val p = configOrNull()
            val left = e.due - SystemClock.elapsedRealtime()
            when {
                p == null || !e.eligible(p, app.boot()) || !app.automatic(p) || !authorized() ||
                    left !in -LATE_GRACE_MS..COUNTDOWN_MS -> manualFallback(e, "recovery checks")
                left <= 0L -> expireLocked(e.id, false)
                synchronized(this) { activeCountdownId == e.id } -> Unit
                else -> try {
                    app.notifyHelp(
                        e,
                        app.getString(R.string.emergency_notify_public_title),
                        app.getString(R.string.emergency_notify_countdown_body),
                        countdown = true,
                    )
                    schedule(e)
                    sampleCountdown(e, p)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    manualFallback(e, "alarm unavailable")
                }
            }
        }
        for (item in repository.unfinished()) {
            when (item.phase) {
                EmergencyPhase.WAITING_FOR_SETTINGS -> retrySettings(item.id)
                EmergencyPhase.SUBMITTING -> {
                    // Never replay a carrier handoff whose outcome is uncertain.
                    val unknown = item.copy(phase = EmergencyPhase.UNKNOWN)
                    repository.update(unknown)
                    publish(unknown)
                }
                else -> {
                    val p = configOrNull()
                    if (
                        p != null &&
                        item.eligible(p, app.boot()) &&
                        authorized() &&
                        System.currentTimeMillis() - item.at in -CLOCK_SKEW_MS..ALERT_MAX_AGE_MS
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
    }

    // Bind retries to the exact encrypted directory that existed when the alert arrived.
    private fun directoryToken(payload: ByteArray): String = UUID.nameUUIDFromBytes(payload).toString()

    private fun retrySettings(id: String) {
        val claimed = synchronized(activeRetries) { activeRetries.add(id) }
        if (!claimed) return
        scope.launch(Dispatchers.IO) {
            try {
                for (seconds in listOf(1L, 5L, 15L, 30L, 60L)) {
                    delay(seconds * 1_000L)
                    try {
                        lock.withLock {
                            val item = repository.event(id)?.takeIf { it.phase == EmergencyPhase.WAITING_FOR_SETTINGS } ?: return@launch
                            val rawDir = repository.loadDirectory()
                            val same = item.boot >= 0 && app.boot() == item.boot && rawDir != null && directoryToken(rawDir) == item.revision
                            if (!same || System.currentTimeMillis() - item.at !in -CLOCK_SKEW_MS..ALERT_MAX_AGE_MS || !authorized()) {
                                repository.update(item.copy(phase = EmergencyPhase.EXPIRED))
                                return@launch
                            }
                            val p = config()
                            val checked = item.copy(revision = p.revision, phase = EmergencyPhase.DETECTED)
                            if (checked.eligible(p, app.boot())) {
                                repository.update(checked)
                                begin(checked, p)
                            } else {
                                repository.update(item.copy(phase = EmergencyPhase.OFF))
                            }
                            return@launch
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        HLog.w("Heartline/Emergency", "Settings retry failed: ${error.javaClass.simpleName}")
                    }
                }
                try {
                    lock.withLock {
                        repository.event(id)?.takeIf { it.phase == EmergencyPhase.WAITING_FOR_SETTINGS }?.let {
                            repository.update(it.copy(phase = EmergencyPhase.UNAVAILABLE))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    HLog.w("Heartline/Emergency", "Cannot close deferred alert: ${failure.javaClass.simpleName}")
                }
            } finally {
                synchronized(activeRetries) { activeRetries.remove(id) }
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
            val p = configOrNull()
            if (p == null && authorized()) {
                val rawDir = repository.loadDirectory() ?: return@withLock insertAlert()
                val waiting = episode(
                    alert.id,
                    alert.atMs,
                    signal,
                    Protection(revision = directoryToken(rawDir)),
                    EmergencyPhase.WAITING_FOR_SETTINGS,
                    EmergencyOrigin.HEALTH_ALERT,
                )
                val (result, inserted) = repository.insertAlertWithEpisode(insertAlert, waiting)
                if (inserted) {
                    retrySettings(alert.id)
                    if (repository.pending() == null && app.alertable()) {
                        runCatching {
                            app.notifyHelp(
                                waiting,
                                app.getString(R.string.emergency_notify_settings_unavailable_title),
                                app.getString(R.string.emergency_notify_settings_unavailable_body),
                            )
                        }
                    }
                }
                return@withLock result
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
            val merged = current.copy(signals = current.signals.filterNot { it.kind == signal.kind } + signal)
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
        clearWatchSession()
        refinement?.cancel()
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
            sampleCountdown(confirmed, p)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            manualFallback(e, "notification or alarm unavailable")
        }
    }

    private fun backgroundAccess(p: Protection): Boolean =
        p.backgroundLocation &&
            (Build.VERSION.SDK_INT < 29 || app.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    internal suspend fun locate(): Point? = gps.acquire()

    private fun watchPoint(id: String): Point? {
        val now = SystemClock.elapsedRealtime()
        val session = watchSession ?: return null
        if (session.id != id) return null
        return session.point?.takeIf { it.usable(System.currentTimeMillis(), now) }
    }

    private fun requestWatch(id: String, peer: String, duration: Long) {
        if (duration <= 0L) return
        synchronized(this) {
            watchSession = WatchSession(id, peer, SystemClock.elapsedRealtime() + duration)
        }
        sendWatchGpsRequest(peer, "$id|$duration".encodeToByteArray()) {
            clearWatchSession(id = id)
        }
    }

    private fun requestWatchIfIdle(id: String, peer: String, duration: Long) {
        if (duration <= 0L) return
        val started = synchronized(this) {
            if (watchSession != null) return@synchronized false
            watchSession = WatchSession(id, peer, SystemClock.elapsedRealtime() + duration)
            true
        }
        if (started) {
            sendWatchGpsRequest(peer, "$id|$duration".encodeToByteArray()) {
                clearWatchSession(id = id)
            }
        }
    }

    @Synchronized
    private fun clearWatchSession(id: String? = null, peer: String? = null): Boolean {
        val current = watchSession ?: return false
        if (id != null && current.id != id) return false
        if (peer != null && current.peer != peer) return false
        watchSession = null
        return true
    }

    @Synchronized
    internal fun acceptWatchPoint(peer: String, body: String) {
        val session = watchSession ?: return
        val elapsed = SystemClock.elapsedRealtime()
        if (session.peer != peer || elapsed > session.until) return
        val point = parseWatchPoint(body, session.id, System.currentTimeMillis(), elapsed) ?: return
        if (session.point?.elapsed?.let { it >= (point.elapsed ?: 0L) } == true) return
        if (watchSession === session) {
            watchSession = session.copy(point = point)
            if (locationStatus.value != null) {
                locationStatus.value = EmergencyLocationStatus.WatchFix(point.accuracy)
            }
        }
    }

    private fun sampleCountdown(e: EmergencyEpisode, p: Protection) {
        synchronized(this) {
            sampling?.cancel()
            sampling = null
            activeCountdownId = e.id
            locationStatus.value = when {
                !p.locationSelected() -> null
                !backgroundAccess(p) || !app.allowed(Manifest.permission.ACCESS_COARSE_LOCATION) ->
                    EmergencyLocationStatus.Unavailable
                else -> EmergencyLocationStatus.SearchingPhone
            }
            if (!backgroundAccess(p) || !p.locationSelected()) return
            sampling = scope.launch(Dispatchers.IO) {
                gps.track(e.due - SystemClock.elapsedRealtime(), foreground = true) { point ->
                    if (backgroundAccess(p)) {
                        synchronized(this@EmergencyCenter) {
                            if (activeCountdownId == e.id) {
                                fix = e.id to point
                                if (watchPoint(e.id) == null) {
                                    locationStatus.value = EmergencyLocationStatus.PhoneFix(
                                        point.accuracy,
                                        locationQuality(point.accuracy),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun expire(id: String, early: Boolean = false) = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
        lock.withLock { expireLocked(id, early) }
    }

    private suspend fun expireLocked(id: String, early: Boolean) {
        val e = repository.pending()?.takeIf { it.id == id } ?: return
        val p = configOrNull()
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
        val point = watchPoint(id)
            ?: fix?.takeIf { it.first == id && backgroundAccess(p) }?.second?.takeIf { it.current(app) }
        stop(e, EmergencyPhase.SUBMITTING)
        deliver(e, p, p.active, point, automatic = !early)
    }

    suspend fun text(
        e: EmergencyEpisode,
        p: Protection,
        contact: Contact,
        point: Point?,
        automatic: Boolean = false,
    ): String {
        val now = System.currentTimeMillis()
        val tick = SystemClock.elapsedRealtime()
        val current = point?.takeIf {
            if (it.source == Point.SOURCE_WATCH) it.usable(now, tick) else it.current(app)
        }?.let { it.copy(at = now - it.age(now, tick)) }
        if (e.origin == EmergencyOrigin.LOCATION_UPDATE) {
            return formatEmergencyMessage(
                copy = app.resolveSmsCopy(contact.smsLanguage),
                contact = contact,
                defaults = p.defaults,
                signals = emptyList(),
                at = e.at,
                point = current,
                automatic = true,
                update = true,
                now = now,
            )
        }
        val profile = if (e.isTest()) null else profiles.profile.first()
        return formatEmergencyMessage(
            copy = app.resolveSmsCopy(contact.smsLanguage),
            contact = contact,
            defaults = p.defaults,
            signals = e.signals,
            at = e.at,
            name = profile?.preferredName.orEmpty(),
            age = profile?.age(),
            point = current,
            automatic = automatic,
            now = now,
        )
    }

    suspend fun manual(
        p: Protection,
        signal: Trigger,
        recipients: Set<String>,
        point: Point?,
        id: String = UUID.randomUUID().toString(),
        from: String = EmergencyOrigin.PHONE,
        watchPeer: String? = null,
        immediate: Boolean = false,
    ): String = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
        lock.withLock {
            if (!p.ready || config().revision != p.revision || !settings.termsAccepted.first()) {
                return@withLock EmergencyPhase.REVIEW_CONTACTS
            }
            if (signal != Trigger.TEST && !settings.onboarded.first()) {
                return@withLock EmergencyPhase.FINISH_SETUP
            }
            val people = p.active.filter { it.id in recipients }
            if (people.isEmpty()) return@withLock EmergencyPhase.NO_ACTIVE_CONTACTS
            val direct = app.direct(p)
            if (signal == Trigger.SOS) {
                val other = repository.recent(System.currentTimeMillis() - MANUAL_SOS_DEDUP_MS).firstOrNull {
                    it.id != id && it.signals.any { s -> s.kind == Trigger.SOS } &&
                        it.phase in deliveryPhases && it.revision == p.revision
                }
                if (other != null) return@withLock EmergencyPhase.ALREADY_REQUESTED
            }
            val e = episode(
                id,
                System.currentTimeMillis(),
                Signal(signal),
                p,
                if (direct) EmergencyPhase.SUBMITTING else EmergencyPhase.MANUAL_ONLY,
                from,
            )
            val pending = if (direct && signal == Trigger.SOS) repository.pending() else null
            if (!repository.insertManualAndReplacePending(e, pending)) {
                return@withLock EmergencyPhase.ALREADY_REQUESTED
            }
            if (signal == Trigger.SAFE || signal == Trigger.SOS) {
                refinement?.cancel()
                clearWatchSession()
            }
            if (direct && signal == Trigger.SOS) {
                finishPractice()
                pending?.let { stop(it, EmergencyPhase.REPLACED_BY_SOS) }
            }
            if (!direct) {
                HLog.i("Heartline/Emergency", "Requires confirmation in Messages")
                if (repository.pending() == null && app.alertable()) {
                    app.notifyHelp(
                        e,
                        app.getString(R.string.emergency_phase_confirm_on_phone),
                        app.getString(R.string.emergency_notify_confirm_body),
                    )
                }
                return@withLock EmergencyPhase.CONFIRM_ON_PHONE
            }
            val canLocate = from == EmergencyOrigin.PHONE || (
                p.backgroundLocation &&
                    (Build.VERSION.SDK_INT < 29 || app.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                )
            val wantsPosition = signal == Trigger.SOS && people.any { (it.fields ?: p.defaults).needsLocation }
            val wantsUpdate = people.any { (it.fields ?: p.defaults).run { needsLocation && followUp } }
            if (wantsPosition && watchPeer != null) {
                requestWatch(id, watchPeer, if (wantsUpdate) WATCH_REFINE_MS else WATCH_INITIAL_MS)
            }
            val location = if (wantsPosition) {
                val end = SystemClock.elapsedRealtime() + WATCH_INITIAL_MS
                val local = if (canLocate) gps.acquire(point, if (immediate) 0L else WATCH_INITIAL_MS) else null
                while (watchPeer != null && watchSession?.id == id && watchPoint(id) == null && SystemClock.elapsedRealtime() < end) {
                    delay(80L)
                }
                watchPoint(id) ?: local
            } else {
                null
            }
            deliver(e, p, people, location)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun deliver(
        e: EmergencyEpisode,
        p: Protection,
        people: List<Contact>,
        point: Point?,
        automatic: Boolean = false,
    ): String {
        var count = 0
        val expected = people.map { EmergencyReceipt(e.id, it.id, -1, DeliveryState.UNKNOWN) }
        if (repository.claim(expected).any { it == -1L }) return EmergencyPhase.ALREADY_REQUESTED
        for (person in people) {
            var handingOff = false
            runCatching {
                if (!app.direct(p)) {
                    HLog.w("Heartline/Emergency", "SMS unavailable: permission or default SIM changed")
                    return@runCatching
                }
                val sms = app.sms(p.sim)
                val body = text(e, p, person, point, automatic)
                val parts = smsParts(body)
                check(parts.size in 1..255)
                HLog.i("Heartline/Emergency", "Prepared SMS parts=${parts.size}")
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
                if (
                    e.origin == EmergencyOrigin.LOCATION_UPDATE &&
                    ((point?.source != Point.SOURCE_WATCH && !canRefine(p)) || SystemClock.elapsedRealtime() >= e.due)
                ) {
                    return@runCatching
                }
                sms.sendMultipartTextMessage(person.number, null, parts, sent, delivered)
                handingOff = true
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
        HLog.i(
            "Heartline/Emergency",
            "Location quality: ${point?.let { locationQuality(it.accuracy).logName } ?: "unavailable"}",
        )
        if (count > 0 && e.canPrepare() && !e.isTest() && e.origin != EmergencyOrigin.LOCATION_UPDATE) refine(e, p, people, point)
        if (refinement?.isActive != true) clearWatchSession(id = e.id)
        return result
    }

    // Best effort only. Never persist coordinates or replay a refinement after process death.
    private fun canRefine(p: Protection): Boolean {
        if (!app.allowed(Manifest.permission.ACCESS_FINE_LOCATION)) return false
        if (backgroundAccess(p)) return true
        val state = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(state)
        return state.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun refine(parent: EmergencyEpisode, p: Protection, people: List<Contact>, original: Point?) {
        refinement?.cancel()
        val opted = people.filter { (it.fields ?: p.defaults).run { needsLocation && followUp } }
        if (opted.isEmpty() || (original != null && original.accuracy <= 2)) return
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        refinement = scope.launch(Dispatchers.IO) {
            try {
                val local = MutableStateFlow<Point?>(null)
                var sampler: Job? = null
                val sentTo = mutableSetOf<String>()
                var wave = 0
                try {
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val remaining = opted.filter { it.id !in sentTo }
                        if (remaining.isEmpty()) break
                        val watchActive = watchSession?.let {
                            it.id == parent.id && SystemClock.elapsedRealtime() <= it.until
                        } == true
                        if (
                            sampler == null &&
                            canRefine(p) &&
                            (!watchActive || (original?.source != Point.SOURCE_WATCH && watchPoint(parent.id) == null))
                        ) {
                            sampler = launch {
                                gps.track(
                                    (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L),
                                    foreground = backgroundAccess(p),
                                ) { local.value = it }
                            }
                        }
                        delay(1_000L)
                        if (!canRefine(p)) sampler?.cancel()
                        val stillWatchActive = watchSession?.let {
                            it.id == parent.id && SystemClock.elapsedRealtime() <= it.until
                        } == true
                        if (
                            sampler?.isActive != true &&
                            !stillWatchActive &&
                            local.value == null &&
                            !(sampler == null && canRefine(p))
                        ) {
                            return@launch
                        }
                        // Stop polling GPS early when every remaining recipient already failed permanently.
                        val statuses = repository.parts(parent.id).groupBy { it.person }
                        if (remaining.all { combinedStatus(statuses[it.id].orEmpty()) == DeliveryState.FAILED }) break
                        val next = (watchPoint(parent.id) ?: local.value?.takeIf { canRefine(p) && it.current(app) })
                            ?.takeIf { it.improves(original) } ?: continue
                        lock.withLock {
                            val currentConfig = configOrNull()
                            if (
                                (next.source != Point.SOURCE_WATCH && !canRefine(p)) ||
                                !app.direct(p) ||
                                !authorized() ||
                                parent.boot < 0 ||
                                parent.boot != app.boot() ||
                                currentConfig?.let { it.ready && it.revision == p.revision } != true ||
                                repository.event(parent.id)?.signals != parent.signals ||
                                repository.pending() != null
                            ) {
                                return@launch
                            }
                            val receipts = repository.parts(parent.id).groupBy { it.person }
                            val receivers = remaining.filter { person ->
                                receipts[person.id].orEmpty().confirmedForUpdate()
                            }
                            if (receivers.isEmpty()) return@withLock
                            if (SystemClock.elapsedRealtime() >= deadline) return@launch
                            val updateId = if (wave == 0) "location-${parent.id}" else "location-${parent.id}-$wave"
                            val update = parent.copy(
                                id = updateId,
                                at = System.currentTimeMillis(),
                                origin = EmergencyOrigin.LOCATION_UPDATE,
                                signals = emptyList(),
                                phase = EmergencyPhase.SUBMITTING,
                                due = deadline,
                            )
                            if (repository.insert(update) != -1L) {
                                val deliveredPhase = deliver(update, p, receivers, next, automatic = true)
                                if (deliveredPhase != EmergencyPhase.ALREADY_REQUESTED) {
                                    sentTo += receivers.map { it.id }
                                    wave++
                                }
                            }
                        }
                    }
                } finally {
                    sampler?.cancel()
                    clearWatchSession(id = parent.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                HLog.w("Heartline/Emergency", "Optional location update unavailable")
            }
        }
    }

    private fun deliveryPhaseTitleRes(phase: String): Int = when (phase) {
        EmergencyPhase.SUBMITTED -> R.string.emergency_delivery_label_submitted
        EmergencyPhase.SENT -> R.string.emergency_delivery_label_sent
        EmergencyPhase.DELIVERED -> R.string.emergency_phase_delivered
        EmergencyPhase.FAILED -> R.string.emergency_delivery_label_failed
        EmergencyPhase.PARTIAL -> R.string.emergency_delivery_label_partial
        EmergencyPhase.UNKNOWN -> R.string.emergency_delivery_label_unknown
        EmergencyPhase.MANUAL_ONLY -> R.string.emergency_delivery_label_manual_only
        EmergencyPhase.SUBMITTING -> R.string.emergency_delivery_label_submitting
        else -> R.string.emergency_delivery_label_unknown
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

    suspend fun command(command: String, peer: String? = null) {
        try {
            processCommand(command, peer)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            HLog.w("Heartline/Emergency", "Watch request failed: ${error.javaClass.simpleName}")
            val verb = command.substringBefore('|')
            val id = command.split('|').getOrNull(1).orEmpty()
            val isPending = try {
                repository.pending()?.id == id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true // Fail closed: never emit Unavailable|0 when pending state cannot be verified.
            }
            if ((verb == "sos" || verb == "now") && Protocol.isSafeId(id) && !isPending) {
                watch("end|$id|${EmergencyPhase.UNAVAILABLE}|0")
            }
        }
    }

    private suspend fun processCommand(command: String, peer: String?) {
        val args = command.split('|')
        val verb = args.first()
        val id = args.getOrNull(1).orEmpty()
        if (!Protocol.isSafeId(id)) return
        if (id.startsWith("practice-")) {
            if (practice.value?.id == id && verb == "cancel") {
                finishPractice(id)
            } else if (practice.value?.id != id) {
                watch("end|$id|${EmergencyPhase.PRACTICE_COMPLETE}|5")
            }
            return
        }
        when (verb) {
            "status" -> repository.event(id)?.let {
                when (it.phase) {
                    EmergencyPhase.COUNTDOWN -> announce(it)
                    EmergencyPhase.SUBMITTING -> watch("end|${it.id}|${EmergencyPhase.SUBMITTING}|1")
                    else -> publish(it)
                }
            } ?: watch("end|$id|${EmergencyPhase.UNAVAILABLE}|0")
            "gps-stop" -> {
                if (peer.isNullOrBlank()) return
                lock.withLock {
                    if (clearWatchSession(id = id, peer = peer) && locationStatus.value != null) {
                        locationStatus.value = EmergencyLocationStatus.WatchOff
                    }
                }
            }
            "gps" -> {
                if (peer.isNullOrBlank()) return
                lock.withLock {
                    val e = repository.pending()?.takeIf { it.id == id } ?: return@withLock
                    val p = config()
                    if (p.locationSelected() && e.eligible(p, app.boot())) {
                        requestWatchIfIdle(id, peer, e.due - SystemClock.elapsedRealtime())
                    }
                }
            }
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
                if (System.currentTimeMillis() - sentAt !in -CLOCK_SKEW_MS..30_000L) {
                    watch("end|$id|${EmergencyPhase.EXPIRED}|5")
                    return
                }
                val p = config()
                val status = manual(
                    p = p,
                    signal = Trigger.SOS,
                    recipients = p.active.map { it.id }.toSet(),
                    point = null,
                    id = id,
                    from = EmergencyOrigin.WATCH,
                    watchPeer = peer?.takeIf { args.getOrNull(3) == "gps" },
                )
                repository.event(id)?.let(::publish) ?: watch("end|$id|$status")
            }
        }
    }

    companion object {
        const val HELP_PATH = Protocol.HELP
        const val WATCH_GPS_PATH = Protocol.HELP_GPS
        const val WATCH_GPS_REQUEST_PATH = Protocol.HELP_GPS_REQUEST
        private const val WATCH_INITIAL_MS = 4_500L
        private const val WATCH_REFINE_MS = 64_500L
        private const val COUNTDOWN_MS = 60_000L
        private const val LATE_GRACE_MS = 30_000L
        private const val CLOCK_SKEW_MS = 10_000L
        private const val MANUAL_SOS_DEDUP_MS = 10_000L
        private const val ALERT_MAX_AGE_MS = 120_000L
        private const val DEDUP_WINDOW_MS = 1_800_000L
        private const val RETENTION_MS = 30L * 86_400_000L
    }
}

private typealias EpisodeWithSignal = EmergencyEpisode
