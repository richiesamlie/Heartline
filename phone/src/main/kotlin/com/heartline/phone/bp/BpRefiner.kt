// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.bp

import com.heartline.logging.HLog
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.BpValidation
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.ml.OnnxInferenceDispatcher
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.bp.BpChannel
import com.heartline.shared.bp.BpEstimate
import com.heartline.shared.bp.BpEstimator
import com.heartline.shared.bp.BpPipeline
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.bp.BpSessionReplay
import com.heartline.shared.bp.HybridBpModel
import com.heartline.shared.bp.MorphologyEmbedder
import com.heartline.shared.bp.PpgEmbedder
import com.heartline.shared.bp.PpgFeatureVector
import com.heartline.shared.bp.PpgFeatures
import com.heartline.shared.dsp.PpgRepair
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Refines incoming blood-pressure readings on the phone using the personal learned model
 * ([HybridBpModel]) once the user's cuff checks beat the classical estimate.
 */
class BpRefiner(
    private val bp: BpRepository,
    private val records: RecordRepository,
    /** Candidate encoders for the personal model; the one with the lowest leave-one-out error wins. */
    private val embedders: () -> List<PpgEmbedder> = { listOf(MorphologyEmbedder) },
) {
    private val sampleCache = ConcurrentHashMap<String, HybridBpModel.Sample>()
    private val sampleCacheLock = Mutex()
    private val embedderCaches = ConcurrentHashMap<IdentityKey, CachingEmbedder>()
    private val trainLock = Mutex()

    private class CachedModel(val key: String, val value: HybridBpModel.Trained?)

    @Volatile
    private var sampleCacheKey: String? = null

    @Volatile
    private var trainedCache: CachedModel? = null

    /** Refines and updates [records] when the personal model improves on the watch's reading; returns the final summary. */
    suspend fun refineIfReady(meta: RecordMeta, wave: FloatArray?): RecordSummary.BloodPressure? {
        val summary = meta.summary as? RecordSummary.BloodPressure ?: return null
        if (summary.watchSystolic != null || summary.algorithm == ALGORITHM_HYBRID) return summary
        val refined = if (wave != null) refine(meta, wave, summary) else null
        if (refined != null) records.updateSummary(meta.id, refined)
        return refined ?: summary
    }

    /** The personal model's refinement of a reading, or null when it isn't yet better than the watch's estimate. */
    internal suspend fun refine(
        meta: RecordMeta,
        wave: FloatArray,
        summary: RecordSummary.BloodPressure,
    ): RecordSummary.BloodPressure? = withContext(OnnxInferenceDispatcher) {
        // The personal model learned steady readings; one taken in another state is left as the watch gave it.
        if (summary.rangeOnly || (summary.bodyState != null && summary.bodyState != "STEADY")) return@withContext null
        val validations = bp.validations.first()
        if (validations.count { it.readingId != meta.id } < HybridBpModel.MIN_SAMPLES) return@withContext null
        val fs = meta.sampleRateHz.takeIf { it > 0 } ?: BpCalibration.PPG_FS
        val cal = bp.calibration.first()?.aligned()
        val polarity = cal?.polarity(BpChannel.PWA_GREEN, fs)
        val cleanWave = PpgRepair.repair(wave) ?: wave
        val features = PpgFeatures.extract(cleanWave, fs, polarity) ?: return@withContext null
        val model = trainedModel(meta.id, fs, cal, validations) ?: return@withContext null
        val classical = BpEstimate(summary.systolic, summary.diastolic, summary.pulse ?: 0, summary.uncertainty ?: 0)
        val (sys, dia) = model.correct(classical, features, cleanWave, fs) ?: return@withContext null
        val refinedSd = maxOf(summary.uncertainty ?: 0, ceil(model.looMaeHybrid * 1.2533).toInt())
        val refinedRangeOnly = refinedSd > BpEstimator.RANGE_ONLY_SD
        val activeCal = cal?.takeIf { it.timedPoints().isNotEmpty() }
        val sysSpan = activeCal?.systolicSpan
        val diaSpan = activeCal?.diastolicSpan
        val beyond = summary.beyondCalibration ||
            (sysSpan != null && (sys < sysSpan.first - BpEstimator.BEYOND_DELTA_SYS || sys > sysSpan.last + BpEstimator.BEYOND_DELTA_SYS)) ||
            (diaSpan != null && (dia < diaSpan.first - BpEstimator.BEYOND_DELTA_DIA || dia > diaSpan.last + BpEstimator.BEYOND_DELTA_DIA))
        val refinedSafety = BpSafety.of(sys, dia).let {
            if (it == BpSafety.VERY_HIGH && summary.heartRateDominated) BpSafety.NONE else it
        }
        val crossedIntoNewSafety = refinedSafety != BpSafety.NONE && refinedSafety != summary.safety
        HLog.i(
            TAG,
            "refined ${summary.systolic}/${summary.diastolic} → $sys/$dia " +
                "(LOO ${"%.1f".format(model.looMaeHybrid)} vs ${"%.1f".format(model.looMaeClassical)})",
        )
        summary.copy(
            systolic = sys,
            diastolic = dia,
            uncertainty = refinedSd,
            beyondCalibration = beyond,
            confirmed = summary.confirmed && !refinedRangeOnly && !crossedIntoNewSafety,
            rangeOnly = refinedRangeOnly,
            algorithm = maxOf(summary.algorithm, ALGORITHM_HYBRID),
            watchSystolic = summary.systolic,
            watchDiastolic = summary.diastolic,
        )
    }

    private suspend fun trainedModel(
        excludingId: String,
        fs: Int,
        cal: com.heartline.shared.bp.BpCalibration?,
        validations: List<BpValidation>,
    ): HybridBpModel.Trained? {
        val key = datasetKey(cal, validations)
        val excludedKey = excludingId.takeIf { id -> validations.any { it.readingId == id } } ?: ""
        val candidates = embedders().map(::cachingEmbedder)
        val embedderKey = candidates.joinToString(",") { System.identityHashCode(it).toString() }
        val modelKey = "$key|$fs|$excludedKey|$embedderKey"
        trainedCache?.takeIf { it.key == modelKey }?.let { return it.value }
        return trainLock.withLock {
            trainedCache?.takeIf { it.key == modelKey }?.let { return@withLock it.value }
            val samples = trainingSamples(excluding = excludingId, preloadedCal = cal, preloadedValidations = validations)
            val trained = if (samples.size < HybridBpModel.MIN_SAMPLES) {
                null
            } else {
                HybridBpModel.trainBest(candidates, samples, fs)
            }
            trainedCache = CachedModel(modelKey, trained)
            trained
        }
    }

    private suspend fun datasetKey(cal: com.heartline.shared.bp.BpCalibration?, validations: List<BpValidation>): String {
        val calPart = cal?.let {
            val extras = it.extraPoints.joinToString(",") { ep -> "${ep.atMs}:${ep.sessionId}" }.hashCode()
            "${it.id}:${it.createdAtMs}:${it.points.size}:${it.extraPoints.size}:$extras"
        } ?: "none"
        val valHash = validations.joinToString("|") { "${it.id}:${it.readingId}:${it.cuffSystolic}:${it.cuffDiastolic}" }.hashCode()
        val referencedIds = buildSet {
            cal?.extraPoints?.forEach { it.sessionId?.let(::add) }
            validations.forEach { v ->
                (records.get(v.readingId)?.summary as? RecordSummary.BloodPressure)?.sessionId?.let(::add)
            }
        }.sorted()
        val sessHash = withContext(Dispatchers.IO) {
            referencedIds.joinToString(",") { id ->
                bp.sessionFile(id)?.takeIf { it.exists() }?.let { "${it.name}:${it.length()}:${it.lastModified()}" } ?: "$id:missing"
            }
        }.hashCode()
        return "$calPart:${validations.size}:$valHash:$sessHash"
    }

    private fun cachingEmbedder(delegate: PpgEmbedder): CachingEmbedder =
        embedderCaches.computeIfAbsent(IdentityKey(delegate)) { CachingEmbedder(delegate) }

    /** Every cuff check whose reading's pulse wave is on the phone. */
    internal suspend fun trainingSamples(
        excluding: String? = null,
        preloadedCal: com.heartline.shared.bp.BpCalibration? = null,
        preloadedValidations: List<BpValidation>? = null,
    ): List<HybridBpModel.Sample> = sampleCacheLock.withLock {
        val cal = preloadedCal ?: bp.calibration.first()?.aligned()
        val validations = preloadedValidations ?: bp.validations.first()
        val key = datasetKey(cal, validations)
        if (sampleCacheKey != key) {
            sampleCache.clear()
            sampleCacheKey = key
        }
        validations.filter { it.readingId != excluding }.mapNotNull { v ->
            sampleCache[v.readingId]?.let { return@mapNotNull it }
            val record = records.get(v.readingId) ?: return@mapNotNull null
            if (cal != null && record.startedAtMs < cal.createdAtMs) return@mapNotNull null
            val s = record.summary as? RecordSummary.BloodPressure ?: return@mapNotNull null
            if (s.rangeOnly || (s.bodyState != null && s.bodyState != "STEADY")) return@mapNotNull null
            val rawWave = records.wave(record) ?: return@mapNotNull null
            val wave = PpgRepair.repair(rawWave) ?: rawWave
            val fs = record.sampleRateHz.takeIf { it > 0 } ?: com.heartline.shared.bp.BpCalibration.PPG_FS
            val polarity = cal?.polarity(BpChannel.PWA_GREEN, fs)
            val features = PpgFeatures.extract(wave, fs, polarity) ?: return@mapNotNull null
            // The classical estimate as the current algorithm gives it (algorithm 6.4: the number
            // shown then may have had a correction since removed), from the reading's raw session
            // and only cuff checks taken strictly before this reading (causal).
            val classical = s.sessionId?.let { bp.session(it) }?.let { log ->
                cal?.let { c ->
                    val own = c.copy(extraPoints = c.extraPoints.filter { it.sessionId != s.sessionId && (it.atMs?.let { at -> at < record.startedAtMs } == true) })
                    withContext(Dispatchers.Default) {
                        val result = BpPipeline.run(own, BpSessionReplay.input(log), record.startedAtMs).outcome
                        (result as? com.heartline.shared.bp.BpOutcome.Ok)?.estimate
                    }
                }
            }
            HybridBpModel.Sample(
                features,
                wave,
                classical?.systolic ?: s.watchSystolic ?: s.systolic,
                classical?.diastolic ?: s.watchDiastolic ?: s.diastolic,
                v.cuffSystolic,
                v.cuffDiastolic,
                fs,
            ).also { sampleCache[v.readingId] = it }
        }
    }

    private class IdentityKey(val ref: PpgEmbedder) {
        override fun equals(other: Any?): Boolean = other is IdentityKey && ref === other.ref

        override fun hashCode(): Int = System.identityHashCode(ref)
    }

    private data class EmbeddingKey(
        val fs: Int,
        val ppgSize: Int,
        val ppgHash: Int,
        val firstSample: Float,
        val midSample: Float,
        val lastSample: Float,
        val heartRateBpm: Double,
        val upstrokeMs: Double,
        val width50Ms: Double,
        val reflectionDelayMs: Double,
        val reflectionIndex: Double,
        val inverted: Boolean,
    )

    internal class CachingEmbedder(private val delegate: PpgEmbedder) : PpgEmbedder {
        private val cache = object : LinkedHashMap<EmbeddingKey, DoubleArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EmbeddingKey, DoubleArray>): Boolean = size > MAX_CACHE_ENTRIES
        }

        override fun embed(ppg: FloatArray?, fs: Int, features: PpgFeatureVector): DoubleArray? {
            val size = ppg?.size ?: -1
            val key = EmbeddingKey(
                fs = fs,
                ppgSize = size,
                ppgHash = ppg?.contentHashCode() ?: 0,
                firstSample = ppg?.firstOrNull() ?: 0f,
                midSample = ppg?.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] } ?: 0f,
                lastSample = ppg?.lastOrNull() ?: 0f,
                heartRateBpm = features.heartRateBpm,
                upstrokeMs = features.upstrokeMs,
                width50Ms = features.width50Ms,
                reflectionDelayMs = features.reflectionDelayMs,
                reflectionIndex = features.reflectionIndex,
                inverted = features.inverted,
            )
            synchronized(cache) { cache[key]?.let { return it } }
            val computed = delegate.embed(ppg, fs, features) ?: return null
            synchronized(cache) {
                cache[key] = computed
            }
            return computed
        }
    }

    private companion object {
        const val TAG = "Heartline/BP"
        const val ALGORITHM_HYBRID = 4
        const val MAX_CACHE_ENTRIES = 256
    }
}
