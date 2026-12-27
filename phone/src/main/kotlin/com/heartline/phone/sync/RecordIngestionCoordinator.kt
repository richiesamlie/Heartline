// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sync

import com.heartline.logging.HLog
import com.heartline.phone.bp.BpRefiner
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.RecordRepository
import com.heartline.phone.ecg.EcgSecondOpinion
import com.heartline.shared.bp.BpSafety
import com.heartline.shared.model.RecordMeta
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.sync.RecordSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Persists incoming watch records in [RecordRepository] and triggers asynchronous post-save enrichment
 * (BP personal refinement + safety alerts, ECG second opinion, and body-weight profile updates).
 */
class RecordIngestionCoordinator(
    private val records: RecordRepository,
    private val bpRefiner: BpRefiner,
    private val secondOpinion: EcgSecondOpinion? = null,
    private val profiles: ProfileRepository? = null,
    private val onBpSafety: suspend (String, Long, RecordSummary.BloodPressure) -> Unit = { _, _, _ -> },
    private val scope: CoroutineScope,
    private val enqueueEnrichment: ((recordId: String, notifiedSafety: BpSafety?) -> Unit)? = null,
    private val onRecordSynced: (suspend (String) -> Unit)? = null,
) : RecordSink {
    override suspend fun contains(id: String) = records.contains(id)

    override suspend fun save(meta: RecordMeta, wave: FloatArray?) {
        if (meta.id.startsWith("demo-", ignoreCase = true)) {
            HLog.w("Heartline/Sync", "rejected synthetic record id=${meta.id}")
            return
        }
        records.save(meta, wave)
        val watchBp = meta.summary as? RecordSummary.BloodPressure
        val immediateSafety = watchBp?.takeIf { it.confirmed && it.safety != BpSafety.NONE }?.let {
            onBpSafety(meta.id, meta.startedAtMs, it)
            it.safety
        }
        if (needsEnrichment(meta)) {
            val enqueue = enqueueEnrichment
            if (enqueue != null) {
                enqueue(meta.id, immediateSafety)
            } else {
                scope.launch { onRecordSaved(meta, wave, alreadyNotifiedBpSafety = immediateSafety) }
            }
        }
        onRecordSynced?.let { hook ->
            runCatching { hook(meta.id) }.onFailure {
                if (it is CancellationException) throw it
                HLog.w("Heartline/HC", "record sync enqueue failed for ${meta.id}", it)
            }
        }
    }

    internal fun needsEnrichment(meta: RecordMeta): Boolean =
        meta.summary is RecordSummary.BloodPressure ||
            meta.summary is RecordSummary.Ecg ||
            meta.summary is RecordSummary.BodyComposition

    override suspend fun delete(id: String) = records.delete(id)

    /** Loads a persisted record and its waveform by ID and runs post-save enrichment (called from [RecordEnrichmentWorker]). */
    suspend fun enrich(recordId: String, alreadyNotifiedBpSafety: BpSafety? = null) {
        val record = records.get(recordId) ?: return
        val wave = records.wave(record)
        val meta = RecordMeta(
            id = record.id,
            kind = record.kind,
            startedAtMs = record.startedAtMs,
            durationMs = record.durationMs,
            sampleRateHz = record.sampleRateHz,
            sampleCount = record.sampleCount,
            summary = record.summary,
        )
        onRecordSaved(meta, wave, alreadyNotifiedBpSafety = alreadyNotifiedBpSafety, rethrowOnFailure = true)
    }

    /** Runs post-save enrichment and notifications for a newly persisted record. */
    suspend fun onRecordSaved(
        meta: RecordMeta,
        wave: FloatArray?,
        alreadyNotifiedBpSafety: BpSafety? = null,
        rethrowOnFailure: Boolean = false,
    ) {
        var firstFailure: Throwable? = null
        val alreadyRefinedBeforeRetry = (meta.summary as? RecordSummary.BloodPressure)?.watchSystolic != null && rethrowOnFailure
        runCatching {
            val final = bpRefiner.refineIfReady(meta, wave)
            if (final != null &&
                !alreadyRefinedBeforeRetry &&
                final.confirmed &&
                final.safety != BpSafety.NONE &&
                final.safety != alreadyNotifiedBpSafety
            ) {
                onBpSafety(meta.id, meta.startedAtMs, final)
            }
            if (final != null) {
                onRecordSynced?.let { hook ->
                    runCatching { hook(meta.id) }.onFailure {
                        if (it is CancellationException) throw it
                        HLog.w("Heartline/HC", "refined record sync enqueue failed for ${meta.id}", it)
                    }
                }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            if (firstFailure == null) firstFailure = it
            HLog.w("Heartline/BP", "refine failed", it)
        }
        secondOpinion?.let { opinion ->
            runCatching { opinion.onRecordSaved(records, meta, wave) }
                .onFailure {
                    if (it is CancellationException) throw it
                    if (firstFailure == null) firstFailure = it
                    HLog.w("Heartline/ECG", "second opinion failed", it)
                }
        }
        profiles?.let { prof ->
            runCatching { prof.onRecordSaved(meta) }
                .onFailure {
                    if (it is CancellationException) throw it
                    if (firstFailure == null) firstFailure = it
                    HLog.w("Heartline/Body", "weight update failed", it)
                }
        }
        if (rethrowOnFailure && firstFailure != null) throw firstFailure
    }
}
