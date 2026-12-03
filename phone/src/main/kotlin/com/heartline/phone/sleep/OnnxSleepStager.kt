// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sleep

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.heartline.logging.HLog
import com.heartline.phone.ml.OnnxRuntimeLock
import com.heartline.phone.ml.createOrtSessionOptions
import com.heartline.phone.ml.extractModelAsset
import com.heartline.shared.sleep.SleepMlFeatures
import com.heartline.shared.sleep.SleepTimeMode
import java.nio.FloatBuffer

/**
 * Predicts calibrated 4-class sleep stage probabilities (`[Wake, Light, Deep, REM]`) per 30-second
 * epoch from an `[T, 96]` feature matrix, or null when the runtime/model is unavailable.
 */
fun interface SleepStager {
    fun stage(features: Array<FloatArray>): Array<FloatArray>?
}

/**
 * Bundled Track 2 MS-TCN + BiGRU 4-member ensemble ONNX runner (`sleep/sleep_staging_tcn_bigru.onnx`,
 * ~3.3 MB). Expected input tensor: `"features"` with shape `[1, T, 96]`; output tensor: `"probs"`
 * with shape `[1, T, 4]` ordered `[Wake, Light, Deep, REM]`.
 */
class OnnxSleepStager private constructor(private val session: OrtSession) :
    SleepStager,
    AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()

    @Volatile private var closed = false

    override fun stage(features: Array<FloatArray>): Array<FloatArray>? {
        if (closed || features.isEmpty()) return null
        val tSteps = features.size
        val nCols = features[0].size
        if (nCols != EXPECTED_FEATURES || features.any { it.size != nCols }) {
            HLog.w(TAG, "unexpected sleep staging feature shape [$tSteps, $nCols], expected $EXPECTED_FEATURES cols")
            return null
        }
        val buf = FloatBuffer.allocate(tSteps * nCols)
        for (row in features) {
            for (v in row) {
                buf.put(if (v.isFinite()) v else 0f)
            }
        }
        buf.rewind()
        return runCatching {
            synchronized(OnnxRuntimeLock) {
                if (closed) return@runCatching null
                OnnxTensor.createTensor(env, buf, longArrayOf(1L, tSteps.toLong(), nCols.toLong())).use { tensor ->
                    session.run(mapOf(INPUT_NAME to tensor)).use { result ->
                        @Suppress("UNCHECKED_CAST")
                        val out = result[0].value as Array<Array<FloatArray>>
                        val probs = out.firstOrNull() ?: return@use null
                        if (probs.size != tSteps || probs.any { row -> row.size != NUM_CLASSES || row.any { !it.isFinite() } }) {
                            return@use null
                        }
                        probs
                    }
                }
            }
        }.onFailure { HLog.w(TAG, "ONNX sleep staging failed", it) }.getOrNull()
    }

    override fun close() {
        synchronized(OnnxRuntimeLock) {
            if (!closed) {
                closed = true
                runCatching { session.close() }
            }
        }
    }

    companion object {
        const val ASSET = "sleep/sleep_staging_tcn_bigru.onnx"
        const val INPUT_NAME = "features"
        const val NUM_CLASSES = 4
        val EXPECTED_FEATURES: Int = SleepMlFeatures.stagingFeatureNames(SleepTimeMode.BOTH).size
        private const val TAG = "Heartline/Sleep"

        fun fromAssets(context: Context): OnnxSleepStager? = runCatching {
            val file = extractModelAsset(context, ASSET)
            createOrtSessionOptions().use { opts ->
                OnnxSleepStager(OrtEnvironment.getEnvironment().createSession(file.path, opts))
            }
        }.onFailure { HLog.w(TAG, "ONNX sleep stager unavailable: ${it.message}") }.getOrNull()
    }
}
