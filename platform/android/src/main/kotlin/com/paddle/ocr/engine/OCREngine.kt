// Copyright (c) 2026 PaddlePaddle Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

// Modified by DawnYew on 2026-10-18: Reject oversized text-region sets before crop allocation.
// Modified by DawnYew on 2026-12-01: Schedule independent line inputs within a bounded output budget.

package com.paddle.ocr.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.ModelConfig
import com.paddle.ocr.model.OCRError
import com.paddle.ocr.model.OCRBox
import com.paddle.ocr.model.OCRResult
import com.dawnyew.platform.ocr.OcrResourceLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.opencv.core.Mat
import com.paddle.ocr.postprocess.BoxSorter
import com.paddle.ocr.postprocess.QuadTextCrop
import com.paddle.ocr.util.BitmapUtils

class OCREngine(
    context: Context,
    private val config: PaddleOCRConfig,
    engineConfig: EngineConfig,
    detModelAsset: String = "models/det/inference.onnx",
    recModelAsset: String = "models/rec/inference.onnx",
    recConfigAsset: String = "models/rec/inference.yml",
) {
    private val lineWorkers = engineConfig.lineWorkers.coerceIn(1, 4)
    private class CropBatch {
        val boxes = mutableListOf<OCRBox>()
        val crops = mutableListOf<Mat>()
        fun close() = crops.forEach { it.release() }
    }

    private val ortManager = ORTSessionManager(context, engineConfig)
    private val detectionEngine: DetectionEngine
    private val recognitionEngine: RecognitionEngine
    val coldLoadTimeMs: Long get() = ortManager.coldLoadTimeMs

    init {
        val configured = try {
            ortManager.loadModels(detModelAsset, recModelAsset)
            val recModelConfig = ModelConfig.parse(context, recConfigAsset)
            recModelConfig
        } catch (t: Throwable) {
            ortManager.release()
            throw t
        }
        detectionEngine = DetectionEngine(ortManager, config)
        recognitionEngine = RecognitionEngine(ortManager, configured.characterList)
    }

    suspend fun run(bitmap: Bitmap): OCREngineResult {
        val srcMat = BitmapUtils.bitmapToBGRMat(bitmap)
        return runWithOwnedMat(srcMat)
    }

    suspend fun run(imageBytes: ByteArray): OCREngineResult {
        val srcMat = BitmapUtils.imdecodeBGR(imageBytes)
        if (srcMat.empty()) {
            srcMat.release()
            throw OCRError.InvalidImage()
        }
        return runWithOwnedMat(srcMat)
    }

    private suspend fun runWithOwnedMat(srcMat: Mat): OCREngineResult {
        return try {
            run(srcMat)
        } finally {
            srcMat.release()
        }
    }

    private suspend fun run(srcMat: Mat): OCREngineResult {
        val totalStart = System.currentTimeMillis()
        val detResult = detectionEngine.detect(srcMat)
        val boxes = detResult.boxes
        require(boxes.size <= com.dawnyew.platform.ocr.OcrResourceLimits.MAX_TEXT_BLOCKS) {
            "Too many OCR text regions; refusing partial-page recognition"
        }

        if (boxes.isEmpty()) {
            val elapsed = System.currentTimeMillis() - totalStart
            return OCREngineResult(
                results = emptyList(),
                detectionTimeMs = detResult.timeMs,
                recognitionTimeMs = 0,
                totalTimeMs = elapsed,
                lineCount = 0,
                detPreprocessMs = detResult.preprocessMs,
                detInferenceMs = detResult.inferenceMs,
                detPostprocessMs = detResult.postprocessMs,
                detInputShape = detResult.inputShape,
                coldLoadTimeMs = ortManager.coldLoadTimeMs,
            )
        }

        // 2. Sort boxes
        val sortedBoxes = BoxSorter.sortInReadingOrder(boxes)

        // 3. Crop and recognize text regions
        var totalRecPreMs = 0L
        var totalRecInfMs = 0L
        var totalRecPostMs = 0L
        var totalRecMs = 0L
        val allResults = mutableListOf<OCRResult>()
        val recInputShapes = mutableListOf<List<Int>>()
        val perLineRecMs = mutableListOf<Long>()
        val batchSize = config.recBatchSize.coerceAtLeast(1)

        // Keep the original tensors: each single-line call retains its own unpadded width.
        // Batches, including their results, stay in detector reading order.
        val waveSize = if (batchSize == 1) lineWorkers else 1
        val remaining = sortedBoxes.iterator()
        while (remaining.hasNext()) {
            currentCoroutineContext().ensureActive()
            val wave = mutableListOf<CropBatch>()
            try {
                while (remaining.hasNext() && wave.size < waveSize) {
                    val batch = CropBatch()
                    wave.add(batch)
                    while (remaining.hasNext() && batch.crops.size < batchSize) {
                        val box = remaining.next()
                        val crop = QuadTextCrop.crop(srcMat, box)
                        if (crop.empty()) {
                            crop.release()
                        } else {
                            batch.crops.add(crop)
                            batch.boxes.add(box)
                        }
                    }
                }
                val batches = wave.filter { it.crops.isNotEmpty() }
                val recStart = SystemClock.elapsedRealtime()
                val readings = recognizeWave(batches)
                totalRecMs += SystemClock.elapsedRealtime() - recStart
                for ((index, batchResult) in readings.withIndex()) {
                    totalRecPreMs += batchResult.preprocessMs
                    totalRecInfMs += batchResult.inferenceMs
                    totalRecPostMs += batchResult.postprocessMs
                    recInputShapes.add(batchResult.inputShape)
                    if (batchSize == 1) perLineRecMs.add(batchResult.timeMs)
                    for ((line, reading) in batchResult.texts.withIndex()) {
                        val (text, confidence) = reading
                        if (confidence >= config.recScoreThresh) {
                            allResults.add(OCRResult(batches[index].boxes[line], text, confidence))
                        }
                    }
                }
            } finally {
                wave.forEach { it.close() }
            }
        }

        val totalElapsed = System.currentTimeMillis() - totalStart
        val pipelineOverhead = totalElapsed - detResult.timeMs - totalRecMs

        return OCREngineResult(
            results = allResults,
            detectionTimeMs = detResult.timeMs,
            recognitionTimeMs = totalRecMs,
            totalTimeMs = totalElapsed,
            lineCount = allResults.size,
            detPreprocessMs = detResult.preprocessMs,
            detInferenceMs = detResult.inferenceMs,
            detPostprocessMs = detResult.postprocessMs,
            recPreprocessMs = totalRecPreMs,
            recInferenceMs = totalRecInfMs,
            recPostprocessMs = totalRecPostMs,
            pipelineOverheadMs = pipelineOverhead,
            coldLoadTimeMs = ortManager.coldLoadTimeMs,
            detInputShape = detResult.inputShape,
            recInputShapes = recInputShapes,
            perLineRecMs = perLineRecMs,
        )
    }

    private suspend fun recognizeWave(batches: List<CropBatch>): List<RecognitionEngine.RecognitionResult> {
        if (batches.size < 2) return batches.map { recognitionEngine.recognize(it.crops) }
        val widths = batches.map { batch -> batch.crops.sumOf { crop ->
            (crop.cols().toLong() * OcrResourceLimits.RECOGNITION_HEIGHT + crop.rows() - 1) / crop.rows()
        } }
        val results = arrayOfNulls<RecognitionEngine.RecognitionResult>(batches.size)
        for (group in boundedLineGroups(widths)) {
            currentCoroutineContext().ensureActive()
            if (group.size == 1) {
                val index = group.single()
                results[index] = recognitionEngine.recognize(batches[index].crops)
            } else {
                // Native inference cannot stop mid-call. Join all readers before the owner releases their Mats.
                coroutineScope {
                    group.map { index -> async(Dispatchers.Default) { recognitionEngine.recognize(batches[index].crops) } }
                        .awaitAll().forEachIndexed { position, result -> results[group[position]] = result }
                }
            }
        }
        return results.map { checkNotNull(it) }
    }

    fun release() {
        ortManager.release()
    }
}

/** The caller supplies up to four independent inputs. Each group bounds simultaneous classifier outputs. */
internal fun boundedLineGroups(widths: List<Long>): List<List<Int>> {
    val limit = 1200L
    if (widths.sum() <= limit) return listOf(widths.indices.toList())
    val groups = mutableListOf<MutableList<Int>>()
    for (index in widths.indices.sortedByDescending { widths[it] }) {
        val fitting = groups.firstOrNull { group -> group.sumOf { widths[it] } + widths[index] <= limit }
        if (fitting == null) groups.add(mutableListOf(index)) else fitting.add(index)
    }
    return groups
}
