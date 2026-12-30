// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sleep

import android.content.Context
import android.content.SharedPreferences
import com.heartline.logging.HLog
import com.heartline.phone.data.HeartRepository
import com.heartline.phone.ml.MlModelRegistry
import com.heartline.phone.ml.OnnxInferenceDispatcher
import com.heartline.phone.ml.RetryableHolder
import com.heartline.shared.hr.ActivityChange
import com.heartline.shared.hr.WatchActivity
import com.heartline.shared.sleep.SleepAnalyzer
import com.heartline.shared.sleep.SleepEpoch
import com.heartline.shared.sleep.SleepHrNormMode
import com.heartline.shared.sleep.SleepMlFeatures
import com.heartline.shared.sleep.SleepPrecision
import com.heartline.shared.sleep.SleepStage
import com.heartline.shared.sleep.SleepStageEpoch
import com.heartline.shared.sleep.SleepTimeMode
import com.heartline.shared.sleep.SleepWakeClassifier
import com.heartline.shared.sleep.StagedSleepSummary
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface SleepSignatureStore {
    fun get(sleepDay: Long): String?

    fun put(sleepDay: Long, signature: String, pruneBeforeDay: Long)

    fun getSkip(sleepDay: Long): String? = null

    fun putSkip(sleepDay: Long, signature: String, pruneBeforeDay: Long) = Unit

    fun removeSkip(sleepDay: Long) = Unit

    fun clear()
}

internal class PrefsSleepSignatureStore(private val prefs: SharedPreferences) : SleepSignatureStore {
    @Synchronized
    override fun get(sleepDay: Long): String? = prefs.getString("$KEY_PREFIX$sleepDay", null)

    @Synchronized
    override fun put(sleepDay: Long, signature: String, pruneBeforeDay: Long) {
        val editor = prefs.edit().putString("$KEY_PREFIX$sleepDay", signature)
        pruneOlder(editor, pruneBeforeDay)
        editor.apply()
    }

    @Synchronized
    override fun getSkip(sleepDay: Long): String? = prefs.getString("$SKIP_KEY_PREFIX$sleepDay", null)

    @Synchronized
    override fun putSkip(sleepDay: Long, signature: String, pruneBeforeDay: Long) {
        val editor = prefs.edit().putString("$SKIP_KEY_PREFIX$sleepDay", signature)
        pruneOlder(editor, pruneBeforeDay)
        editor.apply()
    }

    @Synchronized
    override fun removeSkip(sleepDay: Long) {
        prefs.edit().remove("$SKIP_KEY_PREFIX$sleepDay").apply()
    }

    private fun pruneOlder(editor: SharedPreferences.Editor, pruneBeforeDay: Long) {
        for (k in prefs.all.keys) {
            val raw = when {
                k.startsWith(KEY_PREFIX) -> k.removePrefix(KEY_PREFIX)
                k.startsWith(SKIP_KEY_PREFIX) -> k.removePrefix(SKIP_KEY_PREFIX)
                else -> continue
            }
            val day = raw.toLongOrNull() ?: continue
            if (day < pruneBeforeDay) editor.remove(k)
        }
    }

    @Synchronized
    override fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_PREFIX = "d_"
        const val SKIP_KEY_PREFIX = "s_"
    }
}

/**
 * Evaluates completed nights on the phone using the Track 2 MS-TCN + BiGRU ONNX stager
 * (`sleep/sleep_staging_tcn_bigru.onnx`) while keeping v1 [SleepAnalyzer] bout boundaries
 * authoritative. Persists 30-second [SleepStageEpoch] results in Room (`sleep_stages`).
 */
class SleepMlEvaluator internal constructor(
    private val heart: HeartRepository,
    private val stager: () -> SleepStager?,
    private val overnightWake: () -> SleepWakeClassifier? = { null },
    private val freeLivingWake: () -> SleepWakeClassifier? = { null },
    private val onClose: () -> Unit = {},
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
    private val signatureStore: SleepSignatureStore? = null,
    private val onNightStaged: suspend (StagedSleepSummary) -> Unit = {},
    private val onDayStaged: suspend (Long) -> Unit = {},
) : AutoCloseable {
    private val evalMutex = Mutex()
    private val lastSignature = ConcurrentHashMap<Long, String>()
    private val lastSkipSignature = ConcurrentHashMap<Long, String>()
    private var lastActFingerprint: String? = null
    private var cachedBoutSpans: List<LongRange> = emptyList()
    private var nextGraceDueMs: Long = Long.MAX_VALUE

    @Volatile
    internal var fullEvalCount: Int = 0
        private set

    override fun close() = onClose()

    /** Clears persisted sleep staging signatures and in-memory fast-path caches after erasure. */
    suspend fun clearCache() = evalMutex.withLock {
        lastSignature.clear()
        lastSkipSignature.clear()
        lastActFingerprint = null
        cachedBoutSpans = emptyList()
        nextGraceDueMs = Long.MAX_VALUE
        signatureStore?.clear()
    }

    /**
     * Stages any completed main sleep bout within the recent lookback window that meets minimum
     * duration (>= 30 min) and 30 s epoch coverage (>= 25% motion and >= 50% HR) and has not
     * already been staged for the same epoch signature.
     *
     * When [incomingEpochSpan] is non-null (a daytime epoch batch without activity transitions),
     * skips scanning `hr_minutes` and `sleep_epochs` in O(1) if recent activities are unchanged and
     * non-open, no ongoing bout's grace window has matured, and [incomingEpochSpan] does not
     * overlap any cached main sleep bout.
     *
     * @return number of nights newly staged and persisted.
     */
    suspend fun evaluateRecentIfNeeded(
        referenceMs: Long = now(),
        incomingEpochSpan: LongRange? = null,
    ): Int {
        var latestStagedSummary: StagedSleepSummary? = null
        val stagedDays = mutableListOf<Long>()
        val stagedNights = evalMutex.withLock {
            val currentZone = zone()
            val fromMs = referenceMs - (LOOKBACK_DAYS + 2) * DAY_MS
            val activities = heart.activitiesSinceOnce(fromMs)
            val actFingerprint = activitiesFingerprint(activities, currentZone)
            if (activities.isEmpty()) {
                lastActFingerprint = actFingerprint
                cachedBoutSpans = emptyList()
                nextGraceDueMs = Long.MAX_VALUE
                return@withLock 0
            }
            val latestActivity = activities.withIndex()
                .maxWithOrNull(compareBy<IndexedValue<ActivityChange>> { it.value.atMs }.thenBy { it.index })
                ?.value
            val openSleepStartMs = latestActivity?.takeIf { it.activity == WatchActivity.ASLEEP }?.atMs
            val hasOpenSleep = openSleepStartMs != null

            if (incomingEpochSpan != null &&
                activities.isNotEmpty() &&
                !hasOpenSleep &&
                actFingerprint == lastActFingerprint &&
                referenceMs < nextGraceDueMs &&
                cachedBoutSpans.none { it.first <= incomingEpochSpan.last && incomingEpochSpan.first <= it.last }
            ) {
                return@withLock 0
            }

            fullEvalCount++
            val minutes = heart.minutesBetween(fromMs, Long.MAX_VALUE)
            val bouts = SleepAnalyzer.extractBouts(activities, minutes, referenceMs)
            val days = SleepAnalyzer.groupByDay(bouts, currentZone).sortedBy { it.day }
            if (days.isEmpty()) {
                lastActFingerprint = actFingerprint
                cachedBoutSpans = emptyList()
                nextGraceDueMs = Long.MAX_VALUE
                return@withLock 0
            }

            val boutSpans = ArrayList<LongRange>(days.size)
            var earliestGrace = Long.MAX_VALUE
            val priorNights = ArrayList<List<SleepEpoch>>()
            var staged = 0

            for (day in days) {
                val main = day.main ?: continue
                if (main.precision != SleepPrecision.EXACT) continue
                val startEpoch = Math.floorDiv(main.startMs, EPOCH_MS) * EPOCH_MS
                val isOpenDay = openSleepStartMs != null &&
                    referenceMs - openSleepStartMs <= SleepAnalyzer.MAX_OPEN_SLEEP_MS &&
                    (openSleepStartMs in main.startMs..main.endMs || day.day == SleepAnalyzer.dayOf(openSleepStartMs, currentZone))

                val effectiveEndMs: Long
                val endExclusive: Long
                val isEarlyWake: Boolean
                if (isOpenDay) {
                    if (openSleepStartMs !in main.startMs..main.endMs) continue
                    val detectedWakeMs = detectEarlyWakeEndMs(startEpoch, minOf(referenceMs, main.endMs), openSleepStartMs)
                        ?: continue
                    effectiveEndMs = detectedWakeMs
                    endExclusive = detectedWakeMs
                    isEarlyWake = true
                    boutSpans += startEpoch..(endExclusive - 1L)
                } else {
                    effectiveEndMs = main.endMs
                    endExclusive = Math.floorDiv(main.endMs + EPOCH_MS - 1L, EPOCH_MS) * EPOCH_MS
                    isEarlyWake = false
                    if (endExclusive <= startEpoch) continue
                    boutSpans += startEpoch..(endExclusive - 1L)
                    val graceEndMs = main.endMs + COMPLETED_GRACE_MS
                    if (graceEndMs > referenceMs) {
                        earliestGrace = minOf(earliestGrace, graceEndMs)
                        continue
                    }
                }

                val nEpochs = ((endExclusive - startEpoch) / EPOCH_MS).toInt()
                if (nEpochs <= 0) continue

                val stored = heart.sleepEpochsBetween(startEpoch, endExclusive).associateBy { it.epochStartMs }
                val grid = List(nEpochs) { i ->
                    val t = startEpoch + i * EPOCH_MS
                    stored[t]?.let(::sanitizeEpoch) ?: SleepEpoch(t)
                }
                val motCount = grid.count { it.nMot > 0 && it.enmoMean?.isFinite() == true }
                val hrCount = grid.count { it.nHr > 0 && it.hrMean?.isFinite() == true }
                val priorSnapshot = priorNights.toList()

                val motCov = motCount.toDouble() / nEpochs
                val hrCov = hrCount.toDouble() / nEpochs
                val sig = "v$MODEL_SIGNATURE_VERSION:$startEpoch:$nEpochs:$motCount:$hrCount"
                if (nEpochs < MIN_STAGING_EPOCHS || motCov < MIN_MOT_COVERAGE || hrCov < MIN_HR_COVERAGE) {
                    val alreadySkipped = lastSkipSignature[day.day] == sig || signatureStore?.getSkip(day.day) == sig
                    lastSkipSignature[day.day] = sig
                    if (!alreadySkipped) {
                        signatureStore?.putSkip(day.day, sig, pruneBeforeDay = day.day - HeartRepository.SLEEP_STAGES_KEPT_DAYS)
                        HLog.i(
                            TAG,
                            "skipped sleep staging day=${day.day} epochs=$nEpochs " +
                                "mot=$motCount (${(motCov * 100).toInt()}%) hr=$hrCount (${(hrCov * 100).toInt()}%)",
                        )
                    }
                    continue
                }
                if (!isEarlyWake) {
                    priorNights += grid
                }
                if (lastSignature[day.day] == sig) continue
                if (!lastSignature.containsKey(day.day)) {
                    val existing = heart.sleepStagesForDay(day.day)
                    val expectedLast = startEpoch + (nEpochs - 1L) * EPOCH_MS
                    val persistedMatch = signatureStore?.let { it.get(day.day) == sig } ?: true
                    if (persistedMatch &&
                        existing.size == nEpochs &&
                        existing.firstOrNull()?.epochStartMs == startEpoch &&
                        existing.lastOrNull()?.epochStartMs == expectedLast
                    ) {
                        lastSignature[day.day] = sig
                        continue
                    }
                }

                val features = SleepMlFeatures.computeStagingFeatures(
                    epochs = grid,
                    priorNights = priorSnapshot,
                    hrNormMode = SleepHrNormMode.NIGHT,
                    timeMode = SleepTimeMode.BOTH,
                )
                val probs = withContext(OnnxInferenceDispatcher) {
                    stager()?.stage(features)
                } ?: continue
                if (probs.size != nEpochs) continue

                val stagedEpochs = List(nEpochs) { idx ->
                    val row = probs[idx]
                    SleepStageEpoch(
                        epochStartMs = grid[idx].epochStartMs,
                        stage = argmaxStage(row),
                        wakeProb = row[0],
                        lightProb = row[1],
                        deepProb = row[2],
                        remProb = row[3],
                    )
                }
                heart.replaceSleepStagesForDay(day.day, stagedEpochs)
                signatureStore?.put(day.day, sig, pruneBeforeDay = day.day - HeartRepository.SLEEP_STAGES_KEPT_DAYS)
                signatureStore?.removeSkip(day.day)
                lastSignature[day.day] = sig
                lastSkipSignature.remove(day.day)
                staged++
                stagedDays += day.day
                StagedSleepSummary.fromStages(day.day, main.startMs, effectiveEndMs, stagedEpochs)?.let {
                    latestStagedSummary = it
                }

                val wakeEp = stagedEpochs.count { it.stage == SleepStage.WAKE }
                val lightEp = stagedEpochs.count { it.stage == SleepStage.LIGHT }
                val deepEp = stagedEpochs.count { it.stage == SleepStage.DEEP }
                val remEp = stagedEpochs.count { it.stage == SleepStage.REM }
                val mode = if (isEarlyWake) " (early wake)" else ""
                HLog.i(
                    TAG,
                    "staged sleep$mode day=${day.day} epochs=$nEpochs mot=$motCount hr=$hrCount " +
                        "(wake=${wakeEp / 2}m light=${lightEp / 2}m deep=${deepEp / 2}m rem=${remEp / 2}m)",
                )
                runCatching {
                    val ovModel = overnightWake()
                    val flModel = freeLivingWake()
                    val (overnightProbs, freeLivingProbs) = withContext(OnnxInferenceDispatcher) {
                        ovModel?.predictProbabilities(
                            epochs = grid,
                            priorNights = priorSnapshot,
                            hrNormMode = SleepHrNormMode.NIGHT,
                        ) to flModel?.predictProbabilities(epochs = grid)
                    }
                    if (overnightProbs != null || freeLivingProbs != null) {
                        val ovThr = ovModel?.defaultThreshold ?: 0.5
                        val flThr = flModel?.defaultThreshold ?: 0.5
                        val overnightMin = overnightProbs?.let { p -> "${p.count { it >= ovThr } / 2}m" } ?: "-"
                        val freeLivingMin = freeLivingProbs?.let { p -> "${p.count { it >= flThr } / 2}m" } ?: "-"
                        HLog.i(
                            TAG,
                            "shadow sleep day=${day.day} overnight_asleep=$overnightMin freeliving_asleep=$freeLivingMin",
                        )
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    HLog.w(TAG, "shadow sleep GBDT failed", it)
                }
            }
            lastActFingerprint = actFingerprint
            cachedBoutSpans = boutSpans
            nextGraceDueMs = earliestGrace
            staged
        }
        latestStagedSummary?.let { summary ->
            runCatching { onNightStaged(summary) }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                HLog.w(TAG, "sleep summary push failed", it)
            }
        }
        for (dayEpoch in stagedDays) {
            runCatching { onDayStaged(dayEpoch) }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                HLog.w(TAG, "sleep day hook failed for day=$dayEpoch", it)
            }
        }
        return stagedNights
    }

    /**
     * Builds a compact [StagedSleepSummary] for the most recent staged night within the watch sync
     * window (48h) so reconnecting watches stay synchronized with the phone.
     */
    suspend fun latestStagedSummary(referenceMs: Long = now()): StagedSleepSummary? {
        val currentZone = zone()
        val fromMs = referenceMs - 4 * DAY_MS
        val activities = heart.activitiesSinceOnce(fromMs)
        if (activities.isEmpty()) return null
        val minutes = heart.minutesBetween(fromMs, Long.MAX_VALUE)
        val bouts = SleepAnalyzer.extractBouts(activities, minutes, referenceMs)
        val days = SleepAnalyzer.groupByDay(bouts, currentZone)
        val cutoff = referenceMs - WATCH_SUMMARY_MAX_AGE_MS
        for (day in days.asReversed()) {
            val main = day.main ?: continue
            if (main.endMs < cutoff) continue
            val stages = heart.sleepStagesForDay(day.day)
            if (stages.isEmpty()) continue
            val stagedEndMs = stages.maxOf { it.epochStartMs } + EPOCH_MS
            val effectiveEndMs = SleepAnalyzer.effectiveEndMs(main, activities, stagedEndMs)
            StagedSleepSummary.fromStages(day.day, main.startMs, effectiveEndMs, stages)?.let {
                return it
            }
        }
        return null
    }

    private suspend fun detectEarlyWakeEndMs(startEpoch: Long, evalLimitMs: Long, openSleepStartMs: Long): Long? {
        val evalEndExclusive = Math.floorDiv(evalLimitMs, EPOCH_MS) * EPOCH_MS
        val totalEpochs = ((evalEndExclusive - startEpoch) / EPOCH_MS).toInt()
        if (totalEpochs < MIN_STAGING_EPOCHS + EARLY_WAKE_CONFIRM_EPOCHS) return null
        val wakeModel = freeLivingWake() ?: return null
        val stored = heart.sleepEpochsBetween(startEpoch, evalEndExclusive).associateBy { it.epochStartMs }
        val fullGrid = List(totalEpochs) { i ->
            val t = startEpoch + i * EPOCH_MS
            stored[t]?.let(::sanitizeEpoch) ?: SleepEpoch(t)
        }
        // Only treat trailing wake as real up to the newest motion-backed epoch so unflushed tail
        // gaps never trigger a premature wake cutoff.
        val latestMotIdx = fullGrid.indexOfLast { it.nMot > 0 && it.enmoMean?.isFinite() == true }
        if (latestMotIdx < MIN_STAGING_EPOCHS + EARLY_WAKE_CONFIRM_EPOCHS - 1) return null
        val scanGrid = fullGrid.subList(0, latestMotIdx + 1)
        val probs = withContext(OnnxInferenceDispatcher) {
            wakeModel.predictProbabilities(epochs = scanGrid)
        }
        if (probs.size != scanGrid.size) return null
        val mask = SleepMlFeatures.postprocessSleepBouts(
            probs = probs,
            threshold = wakeModel.defaultThreshold,
            smoothWin = 5,
            minBoutEpochs = EARLY_WAKE_MIN_SLEEP_EPOCHS,
            maxWakeGapEpochs = 120,
        )
        val lastSleepIdx = mask.indexOfLast { it }
        if (lastSleepIdx < 0) return null
        val trailingWakeEpochs = scanGrid.lastIndex - lastSleepIdx
        if (trailingWakeEpochs < EARLY_WAKE_CONFIRM_EPOCHS) return null
        val trailing = scanGrid.subList(lastSleepIdx + 1, scanGrid.size)
        val trailingMot = trailing.count { it.nMot > 0 && it.enmoMean?.isFinite() == true }
        if (trailingMot < EARLY_WAKE_MIN_TRAILING_MOT_EPOCHS ||
            trailingMot.toDouble() / trailing.size < EARLY_WAKE_MIN_TRAILING_MOT_RATIO
        ) {
            return null
        }
        val detectedWakeMs = scanGrid[lastSleepIdx].epochStartMs + EPOCH_MS
        if (detectedWakeMs <= openSleepStartMs) return null
        if (((detectedWakeMs - startEpoch) / EPOCH_MS).toInt() < MIN_STAGING_EPOCHS) return null
        return detectedWakeMs
    }

    private fun activitiesFingerprint(activities: List<ActivityChange>, zone: ZoneId): String = buildString {
        append(zone.id).append('|').append(activities.size)
        for (act in activities) {
            append('|').append(act.atMs).append(':').append(act.activity.ordinal)
        }
    }

    private fun sanitizeEpoch(epoch: SleepEpoch): SleepEpoch =
        if (epoch.nMot <= 1) {
            epoch.copy(
                nMot = 0,
                enmoMean = null,
                enmoStd = null,
                enmoP90 = null,
                enmoMax = null,
                vmStd = null,
                madVm = null,
                axisStdSum = null,
                anglezMean = null,
                anglezStd = null,
            )
        } else {
            epoch
        }

    /** Shadow inference using bundled overnight motion+HR GBDT (`sleep/overnight_motion_hr_gbdt.json`). */
    internal fun classifyOvernightShadow(
        epochs: List<SleepEpoch>,
        priorNights: List<List<SleepEpoch>> = emptyList(),
    ): DoubleArray? = overnightWake()?.predictProbabilities(
        epochs = epochs,
        priorNights = priorNights,
        hrNormMode = SleepHrNormMode.NIGHT,
    )

    /** Shadow inference using bundled free-living motion GBDT (`sleep/freeliving_motion_gbdt.json`). */
    internal fun classifyFreeLivingShadow(epochs: List<SleepEpoch>): DoubleArray? =
        freeLivingWake()?.predictProbabilities(epochs = epochs)

    private fun argmaxStage(probs: FloatArray): SleepStage {
        var bestIdx = 0
        var bestVal = probs[0]
        for (i in 1 until probs.size) {
            if (probs[i] > bestVal) {
                bestVal = probs[i]
                bestIdx = i
            }
        }
        return when (bestIdx) {
            0 -> SleepStage.WAKE
            1 -> SleepStage.LIGHT
            2 -> SleepStage.DEEP
            else -> SleepStage.REM
        }
    }

    companion object {
        const val OVERNIGHT_MODEL_ASSET = "sleep/overnight_motion_hr_gbdt.json"
        const val FREELIVING_MODEL_ASSET = "sleep/freeliving_motion_gbdt.json"
        const val MODEL_SIGNATURE_VERSION = 2
        const val EPOCH_MS = 30_000L
        const val LOOKBACK_DAYS = 7
        const val COMPLETED_GRACE_MS = 10 * 60_000L
        const val MIN_STAGING_EPOCHS = 60
        const val MIN_HR_COVERAGE = 0.50
        const val MIN_MOT_COVERAGE = 0.25
        const val EARLY_WAKE_CONFIRM_EPOCHS = 10
        const val EARLY_WAKE_MIN_SLEEP_EPOCHS = 40
        const val EARLY_WAKE_MIN_TRAILING_MOT_EPOCHS = 6
        const val EARLY_WAKE_MIN_TRAILING_MOT_RATIO = 0.30
        private const val WATCH_SUMMARY_MAX_AGE_MS = 48 * 3_600_000L
        private const val DAY_MS = 86_400_000L
        private const val TAG = "Heartline/Sleep"

        fun fromAssets(
            context: Context,
            heart: HeartRepository,
            idleScope: CoroutineScope? = null,
            onNightStaged: suspend (StagedSleepSummary) -> Unit = {},
            onDayStaged: suspend (Long) -> Unit = {},
        ): SleepMlEvaluator {
            val stagerHolder = RetryableHolder(
                idleTimeoutMs = MlModelRegistry.DEFAULT_IDLE_TIMEOUT_MS,
                idleScope = idleScope,
                register = true,
            ) { OnnxSleepStager.fromAssets(context) }
            val overnightHolder = RetryableHolder(
                idleTimeoutMs = MlModelRegistry.DEFAULT_IDLE_TIMEOUT_MS,
                idleScope = idleScope,
                register = true,
            ) {
                runCatching {
                    val text = context.assets.open(OVERNIGHT_MODEL_ASSET).use { it.readBytes().decodeToString() }
                    SleepWakeClassifier.parse(text, includeHr = true)
                }.onFailure { HLog.w(TAG, "overnight GBDT unavailable", it) }.getOrNull()
            }
            val freeLivingHolder = RetryableHolder(
                idleTimeoutMs = MlModelRegistry.DEFAULT_IDLE_TIMEOUT_MS,
                idleScope = idleScope,
                register = true,
            ) {
                runCatching {
                    val text = context.assets.open(FREELIVING_MODEL_ASSET).use { it.readBytes().decodeToString() }
                    SleepWakeClassifier.parse(text, includeHr = false)
                }.onFailure { HLog.w(TAG, "free-living GBDT unavailable", it) }.getOrNull()
            }
            val sigStore = PrefsSleepSignatureStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
            return SleepMlEvaluator(
                heart = heart,
                stager = stagerHolder::get,
                overnightWake = overnightHolder::get,
                freeLivingWake = freeLivingHolder::get,
                onClose = {
                    stagerHolder.close()
                    overnightHolder.close()
                    freeLivingHolder.close()
                },
                signatureStore = sigStore,
                onNightStaged = onNightStaged,
                onDayStaged = onDayStaged,
            )
        }

        private const val PREFS_NAME = "sleep_ml_signatures"
    }
}
