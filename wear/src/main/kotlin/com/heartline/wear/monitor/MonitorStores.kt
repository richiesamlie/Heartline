// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.heartline.datalayer.DeepLinks
import com.heartline.shared.nav.EntryLinks
import com.heartline.shared.nav.EntrySource
import androidx.core.app.NotificationCompat
import com.heartline.shared.hr.AlertKind
import com.heartline.logging.HLog
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.describe
import com.heartline.shared.hr.HrBatch
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.ActivityTimeline
import com.heartline.shared.hr.HeartLimits
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.VitalAlert
import com.heartline.shared.hr.HrContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.hr.MonitorState
import com.heartline.shared.hr.StepSpan
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.irn.IrnState
import com.heartline.shared.stress.StressHistory
import com.heartline.shared.vitals.VitalsHistory
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.model.EcgNote
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.Temperature
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.StagedSleepSummary
import com.heartline.shared.sync.AlertDelivery
import com.heartline.shared.sync.AlertRead
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.inQuietHours
import com.heartline.wear.MainActivity
import com.heartline.wear.R
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.format.WatchRecordFormat
import com.heartline.wear.sensor.SyncScheduler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString

/** Settings shared with the phone (newer copy wins), persisted on the watch. */
class WatchSettingsStore(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val prefs = context.getSharedPreferences("monitor", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val settings: StateFlow<MonitorSettings> = mutable.asStateFlow()

    private fun load(): MonitorSettings = decodePref<MonitorSettings>(KEY) ?: MonitorSettings()

    private inline fun <reified T> decodePref(key: String): T? {
        val raw = prefs.getString(key, null) ?: return null
        return runCatching { Protocol.json.decodeFromString<T>(raw) }
            .onFailure { HLog.w(STORE_TAG, "failed to decode $key; ignoring stored value", it) }
            .getOrNull()
    }

    @Synchronized
    fun update(settings: MonitorSettings) {
        prefs.edit().putString(KEY, Protocol.json.encodeToString(settings)).apply()
        mutable.value = settings
    }

    /** A copy from the phone: kept only if newer. @return true when it replaced ours. */
    @Synchronized
    fun offer(incoming: MonitorSettings): Boolean {
        if (!incoming.isNewerThan(mutable.value)) return false
        update(incoming)
        return true
    }

    /** A change made on the watch, stamped now so it wins over the phone's older copy. */
    @Synchronized
    fun change(transform: (MonitorSettings) -> MonitorSettings): MonitorSettings =
        transform(mutable.value).copy(updatedAtMs = maxOf(now(), mutable.value.updatedAtMs + 1)).also(::update)

    /** Latest background heart rate, for the complication and tile. */
    var latestHeartRate: Int?
        @Synchronized get() = prefs.getInt(KEY_HR, -1).takeIf { it > 0 }
        @Synchronized set(value) = prefs.edit().putInt(KEY_HR, value ?: -1).apply()

    private val heartState = MutableStateFlow(heartToday())

    /** Today's heart rate (latest, lowest, highest) for tiles and complications; changes once a minute. */
    val heart: StateFlow<HeartToday?> = heartState.asStateFlow()

    /** Clears persisted history and all in-memory caches (including staged sleep and activity). */
    @Synchronized
    fun clearHistory(settings: MonitorSettings = mutable.value) {
        check(prefs.edit().clear().putString(KEY, Protocol.json.encodeToString(settings)).commit())
        cachedIrnState = null
        cachedMonitorState = null
        limitsLoaded = false
        cachedLimits = null
        cachedActivity = null
        activityMutable.value = ActivityTimeline()
        stagedSleepLoaded = false
        cachedStagedSleep = null
        stagedSleepMutable.value = null
        activitySigLoaded = false
        cachedActivitySig = null
        cachedVitals = null
        cachedStress = null
        pendingSpo2RecheckLoaded = false
        cachedPendingSpo2Recheck = null
        heartState.value = null
        mutable.value = settings
    }

    @Synchronized
    fun recordHeartRate(bpm: Int, day: Long = localDay(), hour: Int = localHour()) {
        val sameDay = prefs.getLong(KEY_HR_DAY, -1) == day
        val today = heartToday()?.takeIf { sameDay }
        val hours = HeartHours.record(if (sameDay) HeartHours.decode(prefs.getString(KEY_HR_HOURS, null)) else HeartHours.empty(), hour, bpm)
        prefs.edit()
            .putInt(KEY_HR, bpm)
            .putLong(KEY_HR_DAY, day)
            .putInt(KEY_HR_MIN, minOf(today?.min ?: bpm, bpm))
            .putInt(KEY_HR_MAX, maxOf(today?.max ?: bpm, bpm))
            .putString(KEY_HR_HOURS, HeartHours.encode(hours))
            .apply()
        heartState.value = heartToday()
    }

    private fun localHour() = java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneId.systemDefault()).hour

    private fun localDay() = java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()

    @Synchronized
    fun heartToday(): HeartToday? {
        val bpm = latestHeartRate ?: return null
        val sameDay = prefs.getLong(KEY_HR_DAY, -1) == localDay()
        return HeartToday(
            bpm,
            prefs.getInt(KEY_HR_MIN, -1).takeIf { sameDay && it > 0 },
            prefs.getInt(KEY_HR_MAX, -1).takeIf { sameDay && it > 0 },
            if (sameDay) HeartHours.decode(prefs.getString(KEY_HR_HOURS, null)) else HeartHours.empty(),
        )
    }

    @Volatile private var cachedIrnState: IrnState? = null
    var irnState: IrnState
        @Synchronized get() = cachedIrnState ?: (decodePref<IrnState>(KEY_IRN) ?: IrnState()).also { cachedIrnState = it }
        @Synchronized set(value) {
            if (cachedIrnState != null && cachedIrnState == value) return
            cachedIrnState = value
            prefs.edit().putString(KEY_IRN, Protocol.json.encodeToString(value)).apply()
        }

    @Volatile private var cachedMonitorState: MonitorState? = null

    /** Recent minutes and alert times of the background monitor (survives a new process). */
    var monitorState: MonitorState
        @Synchronized get() = cachedMonitorState ?: (decodePref<MonitorState>(KEY_MONITOR) ?: MonitorState()).also { cachedMonitorState = it }
        @Synchronized set(value) {
            if (cachedMonitorState != null && cachedMonitorState == value) return
            cachedMonitorState = value
            prefs.edit().putString(KEY_MONITOR, Protocol.json.encodeToString(value)).apply()
        }

    @Volatile private var limitsLoaded = false
    @Volatile private var cachedLimits: HeartLimits? = null

    /** The personal limits in use (from the latest batch), for the settings screen. */
    var limits: HeartLimits?
        @Synchronized get() {
            if (!limitsLoaded) {
                cachedLimits = decodePref<HeartLimits>(KEY_LIMITS)
                limitsLoaded = true
            }
            return cachedLimits
        }
        @Synchronized set(value) {
            if (limitsLoaded && cachedLimits == value) return
            cachedLimits = value
            limitsLoaded = true
            prefs.edit().putString(KEY_LIMITS, value?.let { Protocol.json.encodeToString(it) }).apply()
        }

    @Volatile
    private var cachedActivity: ActivityTimeline? = null
    private val activityMutable = MutableStateFlow<ActivityTimeline?>(null)

    /** Sleep, workouts and steps as the watch recognised them. */
    var activity: ActivityTimeline
        @Synchronized get() = cachedActivity
            ?: (decodePref<ActivityTimeline>(KEY_ACTIVITY) ?: ActivityTimeline())
                .also {
                    cachedActivity = it
                    activityMutable.value = it
                }
        @Synchronized private set(value) {
            cachedActivity = value
            activityMutable.value = value
            prefs.edit().putString(KEY_ACTIVITY, Protocol.json.encodeToString(value)).apply()
        }

    /** Observable activity timeline for watch UI (read-only sleep card). */
    val activityFlow: StateFlow<ActivityTimeline> by lazy {
        synchronized(this) {
            if (activityMutable.value == null) activityMutable.value = activity
        }
        @Suppress("UNCHECKED_CAST")
        activityMutable as StateFlow<ActivityTimeline>
    }

    @Volatile private var stagedSleepLoaded = false
    @Volatile private var cachedStagedSleep: StagedSleepSummary? = null
    private val stagedSleepMutable = MutableStateFlow<StagedSleepSummary?>(null)

    /** Latest phone-staged sleep summary so watch cards match the phone's ML sleep totals. */
    var stagedSleep: StagedSleepSummary?
        @Synchronized get() {
            if (!stagedSleepLoaded) {
                cachedStagedSleep = decodePref<StagedSleepSummary>(KEY_STAGED_SLEEP)
                stagedSleepLoaded = true
                stagedSleepMutable.value = cachedStagedSleep
            }
            return cachedStagedSleep
        }
        @Synchronized set(value) {
            cachedStagedSleep = value
            stagedSleepLoaded = true
            stagedSleepMutable.value = value
            val edit = prefs.edit()
            if (value == null) edit.remove(KEY_STAGED_SLEEP) else edit.putString(KEY_STAGED_SLEEP, Protocol.json.encodeToString(value))
            edit.apply()
        }

    /** Observable phone-staged sleep summary for watch sleep UI and launcher. */
    val stagedSleepFlow: StateFlow<StagedSleepSummary?> by lazy {
        stagedSleep
        stagedSleepMutable
    }

    @Synchronized
    fun updateStagedSleep(summary: StagedSleepSummary) {
        val current = stagedSleep
        // Ignore stale deliveries from older sleep days so out-of-order sync never regresses UI.
        if (current != null && summary.day < current.day) return
        stagedSleep = summary
    }

    @Synchronized
    fun recordActivity(change: ActivityChange) {
        activity = activity.withChange(change, now())
    }

    @Synchronized
    fun recordSteps(spans: List<StepSpan>) {
        activity = activity.withSteps(spans, now())
    }

    /** What the wearer was doing in a minute, if the watch knows. */
    fun activityAt(minuteStartMs: Long): HrContext? = activity.contextAt(minuteStartMs)

    /** Steps in a minute, or null when the watch has no step counts covering that minute yet. */
    fun stepsAt(minuteStartMs: Long): Int? {
        val timeline = activity
        val latestStepEnd = timeline.steps.maxOfOrNull { it.endMs } ?: return null
        if (minuteStartMs >= latestStepEnd) return null
        return kotlin.math.round(timeline.stepsPerMinute(minuteStartMs)).toInt()
    }

    @Volatile private var activitySigLoaded = false
    @Volatile private var cachedActivitySig: String? = null

    private fun getLastSentActivitySig(): String? {
        if (!activitySigLoaded) {
            cachedActivitySig = prefs.getString(KEY_LAST_SENT_ACT_SIG, null)
            activitySigLoaded = true
        }
        return cachedActivitySig
    }

    private fun setLastSentActivitySig(sig: String?) {
        cachedActivitySig = sig
        activitySigLoaded = true
        prefs.edit().apply {
            if (sig == null) remove(KEY_LAST_SENT_ACT_SIG) else putString(KEY_LAST_SENT_ACT_SIG, sig)
        }.apply()
    }

    private fun activitySignature(changes: List<ActivityChange>): String {
        if (changes.isEmpty()) return ""
        var hash = 1_125_899_906_842_597L
        for (c in changes) {
            hash = hash * 31L + c.atMs
            hash = hash * 31L + c.activity.ordinal
        }
        return "${changes.size}:${changes.first().atMs}:${changes.last().atMs}:$hash"
    }

    /**
     * Returns activities to attach to an [HrBatch]: preserves explicit batches, attaches stored
     * activities only when changed or a resend was requested, and avoids repeating the full 48h list.
     */
    @Synchronized
    fun activitiesToAttach(explicit: List<ActivityChange>): List<ActivityChange> {
        val current = activity.changes
        if (explicit.isNotEmpty()) {
            if (explicit == current) setLastSentActivitySig(activitySignature(explicit))
            return explicit
        }
        if (current.isEmpty()) return emptyList()
        val sig = activitySignature(current)
        if (sig == getLastSentActivitySig()) return emptyList()
        setLastSentActivitySig(sig)
        return current
    }

    /** Forces the next [HrBatch] to carry stored activities (on HELLO or reconnect). */
    @Synchronized
    fun requestActivityResend() {
        setLastSentActivitySig(null)
    }

    /**
     * Returns stored activities to push right after phone reconnect (throttled to avoid flapping
     * bursts); when throttled, the caller should call [requestActivityResend].
     */
    @Synchronized
    fun reconnectActivitiesToSend(nowMs: Long = now()): List<ActivityChange> {
        val current = activity.changes
        if (current.isEmpty()) return emptyList()
        val lastPush = prefs.getLong(KEY_LAST_RECONNECT_ACT_PUSH, 0L)
        if (lastPush > 0L && nowMs - lastPush < RECONNECT_ACTIVITY_PUSH_MIN_MS) return emptyList()
        prefs.edit().putLong(KEY_LAST_RECONNECT_ACT_PUSH, nowMs).apply()
        setLastSentActivitySig(activitySignature(current))
        return current
    }

    @Volatile private var cachedVitals: VitalsHistory? = null

    /** Blood-oxygen and skin-temperature history (daily values, notices). */
    var vitals: VitalsHistory
        @Synchronized get() = cachedVitals ?: (decodePref<VitalsHistory>(KEY_VITALS) ?: VitalsHistory()).also { cachedVitals = it }
        @Synchronized set(value) {
            if (cachedVitals != null && cachedVitals == value) return
            cachedVitals = value
            prefs.edit().putString(KEY_VITALS, Protocol.json.encodeToString(value)).apply()
        }

    @Synchronized
    fun updateVitals(transform: (VitalsHistory) -> VitalsHistory): VitalsHistory {
        val current = vitals
        val next = transform(current)
        if (next != current) vitals = next
        return next
    }

    @Volatile private var cachedStress: StressHistory? = null

    /** Stress history from the rhythm windows (daily values, recent windows, notices). */
    var stress: StressHistory
        @Synchronized get() = cachedStress ?: (decodePref<StressHistory>(KEY_STRESS) ?: StressHistory()).also { cachedStress = it }
        @Synchronized set(value) {
            if (cachedStress != null && cachedStress == value) return
            cachedStress = value
            prefs.edit().putString(KEY_STRESS, Protocol.json.encodeToString(value)).apply()
        }

    @Synchronized
    fun updateStress(transform: (StressHistory) -> StressHistory): StressHistory {
        val current = stress
        val next = transform(current)
        if (next != current) stress = next
        return next
    }

    /** The latest background SpO2 and temperature readings, and the air temperature then. */
    var lastSpo2Ms: Long
        get() = prefs.getLong(KEY_LAST_SPO2, 0)
        set(value) = prefs.edit().putLong(KEY_LAST_SPO2, value).apply()
    var lastTempMs: Long
        get() = prefs.getLong(KEY_LAST_TEMP, 0)
        set(value) = prefs.edit().putLong(KEY_LAST_TEMP, value).apply()
    var lastAmbientC: Float?
        get() = prefs.getFloat(KEY_LAST_AMBIENT, Float.NaN).takeIf { !it.isNaN() }
        set(value) = prefs.edit().putFloat(KEY_LAST_AMBIENT, value ?: Float.NaN).apply()

    /** SpO2 tries put off in the slot [spo2RetrySlot] because the wearer was moving. */
    var spo2Retries: Int
        get() = prefs.getInt(KEY_SPO2_RETRIES, 0)
        set(value) = prefs.edit().putInt(KEY_SPO2_RETRIES, value).apply()
    var spo2RetrySlot: Long
        get() = prefs.getLong(KEY_SPO2_RETRY_SLOT, -1)
        set(value) = prefs.edit().putLong(KEY_SPO2_RETRY_SLOT, value).apply()
    var spo2NextRetryAtMs: Long
        get() = prefs.getLong(KEY_SPO2_NEXT_RETRY, 0)
        set(value) = prefs.edit().putLong(KEY_SPO2_NEXT_RETRY, value).apply()

    /** Safely transforms and persists the watch heart monitor state. */
    @Synchronized
    fun updateMonitorState(transform: (MonitorState) -> MonitorState): MonitorState {
        val current = monitorState
        val next = transform(current)
        if (next != current) monitorState = next
        return next
    }

    /** Since when the wearer has been asleep (null when not asleep or no activity transitions exist). */
    fun asleepSince(
        nowMs: Long,
        @Suppress("UNUSED_PARAMETER") settings: MonitorSettings? = null,
        @Suppress("UNUSED_PARAMETER") zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): Long? {
        val changes = activity.changes.filter { it.atMs <= nowMs }
        if (changes.isEmpty()) return null
        if (changes.last().activity != WatchActivity.ASLEEP) return null
        var since = changes.last().atMs
        var i = changes.lastIndex - 1
        while (i >= 0) {
            if (changes[i].activity == WatchActivity.ASLEEP) {
                since = changes[i].atMs
                i--
            } else {
                var prevSleep = i - 1
                while (prevSleep >= 0 && changes[prevSleep].activity != WatchActivity.ASLEEP) prevSleep--
                if (prevSleep >= 0 && since - changes[prevSleep + 1].atMs <= SLEEP_GAP_MS) {
                    since = changes[prevSleep].atMs
                    i = prevSleep - 1
                } else {
                    break
                }
            }
        }
        return since
    }

    /** Time of the latest background heart rate (the watch was worn then). */
    var lastPassiveHeartRateMs: Long?
        get() = prefs.getLong(KEY_LAST_PASSIVE, -1).takeIf { it > 0 }
        set(value) = prefs.edit().putLong(KEY_LAST_PASSIVE, value ?: -1).apply()

    /** Start of the eligible grace period while waiting for an initial passive heart rate. */
    var noPassiveHrSinceMs: Long?
        @Synchronized get() = prefs.getLong(KEY_NO_PASSIVE_SINCE, -1).takeIf { it > 0 }
        @Synchronized set(value) {
            prefs.edit().putLong(KEY_NO_PASSIVE_SINCE, value ?: -1).apply()
        }

    @Volatile private var pendingSpo2RecheckLoaded = false
    @Volatile private var cachedPendingSpo2Recheck: PendingSpo2Recheck? = null

    /** Persisted pending low-SpO2 re-check state across worker exits and CPU deep sleep. */
    var pendingSpo2Recheck: PendingSpo2Recheck?
        @Synchronized get() {
            if (!pendingSpo2RecheckLoaded) {
                cachedPendingSpo2Recheck = decodePref<PendingSpo2Recheck>(KEY_PENDING_SPO2_RECHECK)
                pendingSpo2RecheckLoaded = true
            }
            return cachedPendingSpo2Recheck
        }
        @Synchronized set(value) {
            cachedPendingSpo2Recheck = value
            pendingSpo2RecheckLoaded = true
            val edit = prefs.edit()
            if (value == null) {
                edit.remove(KEY_PENDING_SPO2_RECHECK)
            } else {
                edit.putString(KEY_PENDING_SPO2_RECHECK, Protocol.json.encodeToString(value))
            }
            edit.apply()
        }

    /** When the motion sensor last saw the wearer start moving (StandTrigger). */
    var lastMotionMs: Long?
        get() = prefs.getLong(KEY_LAST_MOTION, -1).takeIf { it > 0 }
        set(value) = prefs.edit().putLong(KEY_LAST_MOTION, value ?: -1).apply()

    /** When the daily heart-rate tile and complication push was last sent. */
    var lastHeartTilePushMs: Long
        get() = prefs.getLong(KEY_LAST_HEART_PUSH, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_HEART_PUSH, value).apply()

    /** When the recent stand probes started (the last two days), to ration them. */
    val standProbes: List<Long>
        @Synchronized get() = prefs.getString(KEY_STAND_PROBES, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    @Synchronized
    fun recordStandProbe(atMs: Long) {
        val kept = (standProbes + atMs).filter { atMs - it <= 2 * 86_400_000L }.sorted()
        prefs.edit().putString(KEY_STAND_PROBES, kept.joinToString(",")).apply()
    }

    /**
     * An ECG result: a regular sinus recording (with or without frequent extra beats, excluding pauses)
     * soon after a rhythm notification makes the next one more cautious. Unreadable, noisy, pause, or
     * sinus-only rate notes leave the state unchanged, while AFib signs, high heart rate, non-sinus
     * low rate, and other inconclusive results clear any suppression timestamp.
     */
    @Synchronized
    fun noteEcg(result: EcgResult, note: EcgNote = EcgNote.NONE, atMs: Long) {
        val regular = when (result) {
            EcgResult.POOR_RECORDING -> return
            EcgResult.SINUS_RHYTHM, EcgResult.FREQUENT_EXTRA_BEATS ->
                if (note == EcgNote.PAUSES) return else true
            EcgResult.LOW_HEART_RATE ->
                if (note == EcgNote.SINUS_SLOW) return else false
            EcgResult.INCONCLUSIVE ->
                if (note == EcgNote.NOISY_RHYTHM || note == EcgNote.SINUS_FAST) return else false
            EcgResult.AFIB_SIGNS, EcgResult.HIGH_HEART_RATE -> false
        }
        val state = irnState
        val next = state.withEcg(regular, atMs)
        if (next != state) irnState = next
    }

    private companion object {
        const val STORE_TAG = "Heartline/Monitor"
        const val KEY = "settings"
        const val KEY_IRN = "irn_state"
        const val KEY_MONITOR = "monitor_state"
        const val KEY_ACTIVITY = "activity"
        const val KEY_LIMITS = "limits"
        const val KEY_VITALS = "vitals"
        const val KEY_STRESS = "stress"
        const val KEY_LAST_SPO2 = "last_spo2"
        const val KEY_LAST_TEMP = "last_temp"
        const val KEY_LAST_AMBIENT = "last_ambient"
        const val KEY_SPO2_RETRIES = "spo2_retries"
        const val KEY_SPO2_RETRY_SLOT = "spo2_retry_slot"
        const val KEY_SPO2_NEXT_RETRY = "spo2_next_retry_at"
        const val KEY_LAST_PASSIVE = "last_passive_hr"
        const val KEY_NO_PASSIVE_SINCE = "no_passive_hr_since"
        const val KEY_PENDING_SPO2_RECHECK = "pending_spo2_recheck"
        const val KEY_LAST_MOTION = "last_motion"
        const val KEY_STAND_PROBES = "stand_probes"
        const val KEY_HR = "latest_hr"
        const val KEY_HR_DAY = "hr_day"
        const val KEY_HR_MIN = "hr_min"
        const val KEY_HR_MAX = "hr_max"
        const val KEY_HR_HOURS = "hr_hours"
        const val KEY_LAST_HEART_PUSH = "last_heart_tile_push"
        const val KEY_LAST_SENT_ACT_SIG = "last_sent_activity_sig"
        const val KEY_LAST_RECONNECT_ACT_PUSH = "last_reconnect_activity_push"
        const val KEY_STAGED_SLEEP = "staged_sleep"
        const val SLEEP_GAP_MS = 20 * 60_000L
        const val RECONNECT_ACTIVITY_PUSH_MIN_MS = 30 * 60_000L
    }
}

/**
 * Latest background heart rate with today's range (null before the first reading today) and each
 * hour's lowest–highest ([hours], 24 entries, null for hours without readings).
 */
data class HeartToday(val bpm: Int, val min: Int?, val max: Int?, val hours: List<IntRange?> = HeartHours.empty())

/** Today's hourly heart-rate ranges, stored as "min-max" per hour ("" when empty). */
object HeartHours {
    fun empty(): List<IntRange?> = List(24) { null }

    fun record(hours: List<IntRange?>, hour: Int, bpm: Int): List<IntRange?> = hours.mapIndexed { i, r ->
        if (i != hour) r else r?.let { minOf(it.first, bpm)..maxOf(it.last, bpm) } ?: bpm..bpm
    }

    fun encode(hours: List<IntRange?>): String = hours.joinToString(",") { it?.let { r -> "${r.first}-${r.last}" } ?: "" }

    fun decode(text: String?): List<IntRange?> {
        val parts = text?.split(",")?.takeIf { it.size == 24 } ?: return empty()
        return parts.map { p -> p.split("-").takeIf { it.size == 2 }?.let { (a, b) -> a.toIntOrNull()?.let { lo -> b.toIntOrNull()?.let { hi -> lo..hi } } } }
    }
}

/** Watch notifications: the ongoing monitoring notice and heart alerts. */
class WatchNotifier(private val context: Context, private val settings: () -> MonitorSettings = { MonitorSettings() }) {
    private val saved = context.getSharedPreferences("watch_alerts", Context.MODE_PRIVATE)
    private val cancelled = mutableMapOf<String, Long>()
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_DEVICES, context.getString(R.string.channel_link_requests), NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MONITOR, context.getString(R.string.channel_monitor), NotificationManager.IMPORTANCE_MIN).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, context.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun openApp() = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun monitoring() = NotificationCompat.Builder(context, CHANNEL_MONITOR)
        .setSmallIcon(R.drawable.ic_heart)
        .setContentTitle(context.getString(R.string.monitor_notification_title))
        .setContentText(context.getString(R.string.monitor_notification_text))
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setOngoing(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(openApp())
        .build()

    fun getAlert(id: String): HealthAlert? = saved.getString(id, null)?.let {
        runCatching { Protocol.json.decodeFromString<HealthAlert>(it) }.getOrNull()
    }

    /** A cancellation may race the off-wrist check on another listener thread. */
    @Synchronized
    fun dismiss(id: String) {
        val now = System.currentTimeMillis()
        cancelled.entries.removeAll { it.value <= now }
        cancelled[id] = now + AlertDelivery.TIMEOUT_MS
        manager.cancel(id, 0)
    }

    private fun allowed(channel: String) = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE &&
        (
            android.os.Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
            )

    /** Missing off-body hardware gives no signal. Only known off-wrist or charging suppresses the post. */
    suspend fun alert(alert: HealthAlert, expiresAtMs: Long = Long.MAX_VALUE): Boolean {
        if (System.currentTimeMillis() >= expiresAtMs || !allowed(CHANNEL_ALERTS) || Charging.isCharging(context)) return false
        if (alert.inQuietHours(settings())) return false
        val wrist = WristState(context)
        try {
            wrist.start()
            for (i in 1..5) {
                if (wrist.offBodyReported) break
                delay(100)
            }
            if (wrist.offBody) return false
        } catch (_: SecurityException) {
            return false
        } finally {
            wrist.stop()
        }
        return post(alert, expiresAtMs)
    }

    @Synchronized
    private fun post(alert: HealthAlert, expiresAtMs: Long): Boolean {
        val now = System.currentTimeMillis()
        if (now >= expiresAtMs || (cancelled[alert.id] ?: 0L) > now) return false
        if (saved.contains(alert.id)) return true
        val (title, text) = AlertText.of(alert, context::getString, fahrenheit = settings().temperatureFahrenheit)
        val publicAlert = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_heart)
            .setContentTitle(context.getString(R.string.channel_alerts))
            .build()
        val builder = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_heart)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicAlert)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setWhen(alert.atMs)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(deepLink(alert.id.hashCode(), "alerts/${alert.id}"))
        if (alert.kind == AlertKind.IRREGULAR_RHYTHM) {
            // Checking with an ECG right away is the most useful next step.
            builder.addAction(R.drawable.ic_heart, context.getString(R.string.alert_take_ecg), deepLink(5, MainActivity.ROUTE_ECG))
        }
        if (alert.vital == VitalAlert.STRESS) {
            // A minute of slow breathing, right from the notice.
            builder.addAction(R.drawable.ic_heart, context.getString(R.string.alert_breathe), deepLink(6, MainActivity.ROUTE_BREATHE))
        }
        return try {
            manager.notify(alert.id, 0, builder.build())
            // The deep link and duplicate suppression survive process recreation. Bound local history.
            val edit = saved.edit()
            if (saved.all.size >= 50) {
                val oldest = saved.all.keys.minByOrNull { getAlert(it)?.atMs ?: 0L }
                oldest?.let {
                    edit.remove(it)
                    manager.cancel(it, 0)
                }
            }
            edit.putString(alert.id, Protocol.json.encodeToString(alert.copy(watchPosted = true))).apply()
            true
        } catch (_: SecurityException) {
            false
        }
    }

    /** Opens [route] in the app (heartline://watch/<route>), not just the home screen. */
    private fun deepLink(requestCode: Int, route: String) = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(Intent.ACTION_VIEW, Uri.parse(DeepLinks.watch(EntryLinks.tag(route, EntrySource.NOTIFICATION))), context, com.heartline.wear.WatchInternalEntryActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Fallback only: the phone opens the calibration screen directly, and an open screen runs each
     * round by itself. This shows when the app was closed; it replaces (never stacks on) the last one.
     */
    fun calibrationRequest(round: Int) {
        if (!allowed(CHANNEL_DEVICES)) return
        val open = deepLink(1, MainActivity.ROUTE_BP_CALIBRATION)
        manager.notify(
            CALIBRATION_ID,
            NotificationCompat.Builder(context, CHANNEL_DEVICES)
                .setLocalOnly(true)
                .setSmallIcon(R.drawable.ic_heart)
                .setContentTitle(context.getString(R.string.bp_calibration_round, round))
                .setContentText(context.getString(R.string.bp_calibrate_notification, round))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build(),
        )
    }

    fun cancelCalibrationRequest() = manager.cancel(CALIBRATION_ID)

    fun cancelOpenRequest() = manager.cancel(OPEN_ID)

    /** Fallback when the phone's direct launch failed: tapping opens the requested screen itself. */
    fun openRequest(route: String) {
        if (!allowed(CHANNEL_DEVICES)) return
        val open = deepLink(4, route)
        manager.notify(
            OPEN_ID,
            NotificationCompat.Builder(context, CHANNEL_DEVICES)
                .setLocalOnly(true)
                .setSmallIcon(R.drawable.ic_heart)
                .setContentTitle(context.getString(R.string.open_request_title))
                .setContentText(context.getString(R.string.open_request_text))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build(),
        )
    }

    companion object {
        const val OPEN_ID = 3
        const val CALIBRATION_ID = 2
        const val CHANNEL_MONITOR = "monitor"
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_DEVICES = "devices"
        const val MONITOR_ID = 1

        fun cancelOpenRequest(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(OPEN_ID)
        }
    }
}

class WatchMonitorOutput(
    private val store: WatchRecordStore,
    private val settings: WatchSettingsStore,
    private val notifier: WatchNotifier,
    private val sync: SyncScheduler,
    private val backgroundSync: () -> Unit = { sync.schedule() },
    private val drainSleepEpochs: suspend () -> List<SleepEpoch> = { emptyList() },
    private val deferredSync: () -> Unit = backgroundSync,
) : MonitorOutput {
    override suspend fun loadIrnState() = settings.irnState

    override suspend fun saveIrnState(state: IrnState) {
        settings.irnState = state
    }

    override suspend fun enqueueBatch(batch: HrBatch) {
        batch.limits?.let { settings.limits = it }
        val attached = settings.activitiesToAttach(batch.activities)
        val payload = if (attached !== batch.activities) batch.copy(activities = attached) else batch
        val epochs = if (payload.sleepEpochs.isEmpty()) drainSleepEpochs() else payload.sleepEpochs
        if (epochs.isEmpty()) {
            store.enqueueMessage(payload.id, Protocol.HR_BATCH, Protocol.json.encodeToString(payload).encodeToByteArray())
        } else {
            val chunks = epochs.chunked(MAX_SLEEP_EPOCHS_PER_BATCH)
            val firstPayload = payload.copy(sleepEpochs = chunks.first())
            store.enqueueMessage(
                firstPayload.id,
                Protocol.HR_BATCH,
                Protocol.json.encodeToString(firstPayload).encodeToByteArray(),
            )
            for (index in 1 until chunks.size) {
                val overflow = HrBatch(
                    id = "${payload.id}-se-$index",
                    minutes = emptyList(),
                    sleepEpochs = chunks[index],
                )
                store.enqueueMessage(
                    overflow.id,
                    Protocol.HR_BATCH,
                    Protocol.json.encodeToString(overflow).encodeToByteArray(),
                )
            }
        }
        if (isImmediateBatch(payload)) backgroundSync() else deferredSync()
    }

    internal fun isImmediateBatch(payload: HrBatch): Boolean =
        payload.activities.isNotEmpty() ||
            payload.spo2.isNotEmpty() ||
            payload.skinTemp.isNotEmpty() ||
            payload.vitals != null ||
            payload.stress.isNotEmpty() ||
            payload.stressLimits != null ||
            payload.spo2Attempts.isNotEmpty() ||
            payload.stands.isNotEmpty() ||
            payload.minutes.any { it.rmssdMs != null }

    /** Enqueues a sleep-boundary activity update immediately so phone Sleep UI updates promptly. */
    suspend fun enqueueActivities(changes: List<ActivityChange>) {
        if (changes.isEmpty()) return
        enqueueBatch(HrBatch(id = java.util.UUID.randomUUID().toString(), minutes = emptyList(), activities = changes))
    }

    override suspend fun deliver(alert: HealthAlert) {
        val posted = notifier.alert(alert)
        // Why it fired, so a notice can be checked from an exported log.
        HLog.i("Heartline/Alert", "fired ${alert.describe()}")
        store.enqueueMessage(alert.id, Protocol.ALERT, Protocol.json.encodeToString(alert.copy(watchPosted = posted)).encodeToByteArray())
        sync.schedule()
    }

    override suspend fun loadMonitorState() = settings.monitorState

    override suspend fun saveMonitorState(state: MonitorState) {
        settings.monitorState = state
    }

    override suspend fun updatePersistedMonitorState(transform: (MonitorState) -> MonitorState): MonitorState =
        settings.updateMonitorState(transform)

    suspend fun markAlertRead(alertId: String) {
        notifier.dismiss(alertId)
        val read = AlertRead(java.util.UUID.randomUUID().toString(), alertId)
        store.enqueueMessage(read.id, Protocol.ALERT_READ, Protocol.json.encodeToString(read).encodeToByteArray())
        sync.schedule()
    }

    override fun latestMinute(bpm: Int) {
        settings.recordHeartRate(bpm)
    }

    companion object {
        /** Keeps each Wear DataLayer `MessageClient` HR_BATCH comfortably below the ~100 KB cap. */
        const val MAX_SLEEP_EPOCHS_PER_BATCH = 150
    }
}

/** Title and text of a heart alert, naming the limit, the wearer's normal and what they were doing (watch strings). */
object AlertText {
    fun of(alert: HealthAlert, string: (Int) -> String, fahrenheit: Boolean = false): Pair<String, String> {
        val sys = alert.bpSystolic
        val dia = alert.bpDiastolic
        if (sys != null && dia != null) {
            val high = BpSafety.of(sys, dia) == BpSafety.VERY_HIGH
            val title = string(if (high) R.string.alert_bp_high_title else R.string.alert_bp_low_title).format(sys, dia)
            return title to string(if (high) R.string.bp_safety_high else R.string.bp_safety_low)
        }
        val bpm = alert.bpm
        val limit = alert.threshold
        val normal = alert.normal
        val change = alert.value?.let { Temperature.format(it.toDouble(), fahrenheit, delta = true).removePrefix("+").substringBefore(" ") } ?: ""
        return when {
            alert.vital == VitalAlert.SPO2_LOW -> string(R.string.alert_spo2_low_title) to if (bpm != null && limit != null) {
                string(R.string.alert_spo2_low_text).format(bpm, limit)
            } else {
                string(R.string.alert_spo2_low_title)
            }
            alert.vital == VitalAlert.STRESS -> string(R.string.alert_stress_title) to string(R.string.alert_stress_text)
            alert.vital == VitalAlert.SPO2_NIGHTS -> string(R.string.alert_spo2_nights_title) to string(R.string.alert_spo2_nights_text)
            alert.vital == VitalAlert.TEMPERATURE -> string(R.string.alert_temp_title) to
                string(if (fahrenheit) R.string.alert_temp_text_f else R.string.alert_temp_text).format(change)
            alert.vital == VitalAlert.COMBINED -> string(R.string.alert_combined_title) to
                string(if (fahrenheit) R.string.alert_combined_text_f else R.string.alert_combined_text).format(change)
            alert.trend == HeartTrend.POSTURAL_RISE ->
                string(R.string.alert_postural_title) to string(R.string.alert_postural_text).format(alert.value?.toInt() ?: 0, normal ?: 0, bpm ?: 0)
            alert.trend == HeartTrend.ELEVATED_RESTING -> string(R.string.alert_trend_title) to if (bpm != null && normal != null) {
                string(R.string.alert_trend_text).format(bpm, normal)
            } else {
                string(R.string.alert_trend_title)
            }
            alert.trend == HeartTrend.HIGH_NORMAL -> string(R.string.alert_high_normal_title) to if (bpm != null) {
                string(R.string.alert_high_normal_text).format(bpm)
            } else {
                string(R.string.alert_high_normal_title)
            }
            alert.kind == AlertKind.IRREGULAR_RHYTHM -> string(R.string.alert_irn_title) to string(R.string.alert_irn_text)
            alert.kind == AlertKind.HIGH_HEART_RATE -> string(R.string.alert_high_title) to when {
                bpm == null -> string(R.string.alert_high_title)
                limit == null -> string(R.string.alert_high_text).format(bpm)
                alert.context == HrContext.EXERCISE || alert.context == HrContext.ACTIVE -> string(R.string.alert_high_exercise_text).format(limit, bpm)
                normal != null -> string(if (alert.context == HrContext.SLEEP) R.string.alert_high_sleep_normal_text else R.string.alert_high_rest_normal_text)
                    .format(bpm, percentFrom(bpm, normal), normal)
                alert.context == HrContext.SLEEP -> string(R.string.alert_high_sleep_text).format(limit, bpm)
                else -> string(R.string.alert_high_rest_text).format(limit, bpm)
            }
            else -> string(R.string.alert_low_title) to when {
                bpm == null -> string(R.string.alert_low_title)
                limit == null -> string(R.string.alert_low_text).format(bpm)
                normal != null -> string(if (alert.context == HrContext.SLEEP) R.string.alert_low_sleep_normal_text else R.string.alert_low_rest_normal_text)
                    .format(bpm, percentFrom(bpm, normal), normal)
                alert.context == HrContext.SLEEP -> string(R.string.alert_low_sleep_text).format(limit, bpm)
                else -> string(R.string.alert_low_rest_text).format(limit, bpm)
            }
        }
    }

    /** How far [bpm] is from [normal], in percent (always positive). */
    fun percentFrom(bpm: Int, normal: Int): Int = if (normal <= 0) 0 else kotlin.math.abs(bpm - normal) * 100 / normal
}
