package com.example.nailnutri.analysis

import android.content.Context
import android.graphics.Bitmap
import com.example.nailnutri.util.ModelVersionProvider
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

object TFLiteClassifier {

    enum class InputNormalization {
        MINUS_ONE_TO_ONE,
        ZERO_TO_ONE,
        RAW_0_255
    }

    enum class ResizeMode {
        CENTER_CROP,
        LETTERBOX
    }

    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    private var labels: List<String> = emptyList()
    private var loadedModelPath: String? = null
    private var inputNormalization: InputNormalization = InputNormalization.MINUS_ONE_TO_ONE
    private var resizeMode: ResizeMode = ResizeMode.CENTER_CROP
    private var outputTemperature: Float = 1.0f
    private var outputClassBiases: FloatArray = FloatArray(0)
    private var recommendedThresholds: Map<String, Float> = emptyMap()
    private var oodMaxProbThreshold: Float = 0.30f
    private var isLoaded = false

    @Synchronized
    fun load(context: Context): Boolean {
        if (isLoaded && interpreter != null) return true
        try {
            val config = ModelVersionProvider.getModelConfig(context)
            val candidateLabels = loadLabels(context, config.labelsPath)
            val norm = parseNormalization(config.inputNormalization)

            if (tryLoadModel(
                    context = context,
                    modelPath = config.modelPath,
                    candidateLabels = candidateLabels,
                    norm = norm,
                    temperature = config.temperature,
                    classBiases = config.classBiases,
                    thresholds = config.recommendedThresholds,
                    modelResizeMode = parseResizeMode(config.resizeMode),
                    oodThreshold = config.oodMaxProbThreshold
                )
            ) {
                return true
            }

            // If versioned model failed contract validation (e.g. legacy 1-class model_v2.tflite),
            // fall back explicitly to the bundled default 6-class model.
            if (config.modelPath != ModelVersionProvider.DEFAULT_MODEL_PATH) {
                val defaultLabels = loadLabels(context, ModelVersionProvider.DEFAULT_LABELS_PATH)
                return tryLoadModel(
                    context = context,
                    modelPath = ModelVersionProvider.DEFAULT_MODEL_PATH,
                    candidateLabels = defaultLabels,
                    norm = InputNormalization.MINUS_ONE_TO_ONE,
                    temperature = 1.0f,
                    classBiases = FloatArray(0),
                    thresholds = emptyMap(),
                    modelResizeMode = ResizeMode.CENTER_CROP,
                    oodThreshold = 0.30f
                )
            }

            isLoaded = false
            return false
        } catch (t: Throwable) {
            t.printStackTrace()
            releaseInternal()
            return false
        }
    }

    private fun tryLoadModel(
        context: Context,
        modelPath: String,
        candidateLabels: List<String>,
        norm: InputNormalization,
        temperature: Float,
        classBiases: FloatArray,
        thresholds: Map<String, Float>,
        modelResizeMode: ResizeMode,
        oodThreshold: Float
    ): Boolean {
        val modelBuffer = loadModelFile(context, modelPath)
        var loadedInterp: Interpreter? = null
        var loadedDelegate: GpuDelegate? = null

        try {
            val delegate = GpuDelegate()
            loadedDelegate = delegate
            val gpuOptions = Interpreter.Options().apply {
                addDelegate(delegate)
                setNumThreads(4)
            }
            loadedInterp = Interpreter(modelBuffer, gpuOptions)
        } catch (_: Throwable) {
            try {
                loadedDelegate?.close()
            } catch (_: Throwable) {}
            loadedDelegate = null
            try {
                val cpuOptions = Interpreter.Options().apply {
                    setNumThreads(4)
                }
                loadedInterp = Interpreter(modelBuffer, cpuOptions)
            } catch (t2: Throwable) {
                t2.printStackTrace()
            }
        }

        val interp = loadedInterp ?: return false
        val outputShape = interp.getOutputTensor(0).shape()
        val numClasses = if (outputShape.size >= 2) outputShape[1] else 0

        // Reject degenerate/mismatched models (such as 1-class model_v2.tflite paired with 6-class labels)
        if (!validateModelContract(numClasses, candidateLabels)) {
            interp.close()
            try {
                loadedDelegate?.close()
            } catch (_: Throwable) {}
            return false
        }

        interpreter = interp
        gpuDelegate = loadedDelegate
        labels = candidateLabels
        loadedModelPath = modelPath
        inputNormalization = norm
        resizeMode = modelResizeMode
        outputTemperature = if (temperature.isFinite() && temperature in 0.1f..10.0f) temperature else 1.0f
        outputClassBiases = if (classBiases.size == numClasses) classBiases.copyOf() else FloatArray(0)
        recommendedThresholds = thresholds.toMap()
        oodMaxProbThreshold = oodThreshold.coerceIn(0.10f, 0.80f)
        isLoaded = true
        return true
    }

    internal fun validateModelContract(numClasses: Int, modelLabels: List<String>): Boolean {
        return numClasses >= 2 && modelLabels.size == numClasses
    }

    internal fun parseNormalization(mode: String?): InputNormalization {
        return when (mode?.trim()?.uppercase(Locale.ROOT)) {
            "ZERO_TO_ONE", "0_1" -> InputNormalization.ZERO_TO_ONE
            "RAW_0_255", "0_255" -> InputNormalization.RAW_0_255
            else -> InputNormalization.MINUS_ONE_TO_ONE
        }
    }

    internal fun parseResizeMode(mode: String?): ResizeMode {
        return when (mode?.trim()?.uppercase(Locale.ROOT)) {
            "LETTERBOX" -> ResizeMode.LETTERBOX
            else -> ResizeMode.CENTER_CROP
        }
    }

    fun getRecommendedThresholdForLabel(label: String): Float? =
        recommendedThresholds[label.trim().lowercase(Locale.ROOT)]

    fun getRecommendedThresholdForCondition(conditionKey: String): Float? {
        val target = conditionKey.trim().lowercase(Locale.ROOT)
        for ((rawLabel, th) in recommendedThresholds) {
            if (mapToConditionOrNull(rawLabel) == target) return th
        }
        return null
    }

    fun getOodMaxProbThreshold(): Float = oodMaxProbThreshold

    fun isAvailable(): Boolean = isLoaded && interpreter != null

    fun getLoadedModelPath(): String? = loadedModelPath

    @Synchronized
    fun release() {
        releaseInternal()
    }

    private fun releaseInternal() {
        try {
            interpreter?.close()
        } catch (_: Throwable) {}
        try {
            gpuDelegate?.close()
        } catch (_: Throwable) {}
        interpreter = null
        gpuDelegate = null
        labels = emptyList()
        loadedModelPath = null
        resizeMode = ResizeMode.CENTER_CROP
        outputTemperature = 1.0f
        outputClassBiases = FloatArray(0)
        recommendedThresholds = emptyMap()
        oodMaxProbThreshold = 0.30f
        isLoaded = false
    }

    @Synchronized
    fun classify(bitmap: Bitmap): List<Pair<String, Float>> {
        val interp = interpreter ?: return emptyList()
        try {
            val inputTensor = interp.getInputTensor(0)
            val inputShape = inputTensor.shape() // [1, height, width, channels]
            val h = if (inputShape.size >= 4) inputShape[1] else 224
            val w = if (inputShape.size >= 4) inputShape[2] else 224
            val inputType = inputTensor.dataType()

            val outputTensor = interp.getOutputTensor(0)
            val outputShape = outputTensor.shape() // [1, numClasses]
            val numClasses = if (outputShape.size >= 2) outputShape[1] else 0
            if (!validateModelContract(numClasses, labels)) {
                return emptyList()
            }

            // Match training resize strategy (center-crop or square letterbox padding)
            val inputImage = when (resizeMode) {
                ResizeMode.LETTERBOX -> resizeBitmapLetterbox(bitmap, w, h)
                ResizeMode.CENTER_CROP -> resizeBitmapPreservingAspect(bitmap, w, h)
            }
            val inputBuffer = if (inputType == DataType.UINT8) {
                bitmapToUint8ByteBuffer(inputImage, w, h)
            } else {
                bitmapToFloatByteBuffer(inputImage, w, h, inputNormalization)
            }
            if (inputImage !== bitmap) inputImage.recycle()

            val output = Array(1) { FloatArray(numClasses) }
            interp.run(inputBuffer, output)
            val probs = output[0]

            // Guard against NaN / Inf outputs
            if (probs.any { !it.isFinite() }) return emptyList()

            val calibrated = applyTemperatureAndBias(probs, outputTemperature, outputClassBiases)
            return labels.mapIndexed { i, label -> label to calibrated[i] }
                .sortedByDescending { it.second }
        } catch (t: Throwable) {
            t.printStackTrace()
            return emptyList()
        }
    }

    fun getTopPrediction(bitmap: Bitmap): Pair<String, Float> {
        val results = classify(bitmap)
        return if (results.isNotEmpty()) results.first() else ("unknown" to 0f)
    }

    /**
     * Maps raw model labels to condition keys in NailClassifier.conditionRegistry.
     * Returns null for unknown/unrecognized labels so callers fall back to CV feature extraction
     * instead of silently returning "brittle".
     */
    fun mapToConditionOrNull(rawLabel: String): String? {
        val label = rawLabel.trim()
        if (label.isEmpty() || label.startsWith("Class_", ignoreCase = true) || label.equals("UNKNOWN", ignoreCase = true)) {
            return null
        }
        return when {
            // Exact Kaggle 6-class dataset labels (nikhilgurav21/nail-disease-detection-dataset)
            label.equals("Healthy_Nail", ignoreCase = true) -> "healthy"
            // Urgent clinical alert: do NOT disguise melanoma as a vitamin B12 deficiency
            label.equals("Acral_Lentiginous_Melanoma", ignoreCase = true) -> "acral_melanoma"
            label.equals("blue_finger", ignoreCase = true) -> "cyanosis"
            label.equals("clubbing", ignoreCase = true) -> "clubbing"
            label.equals("pitting", ignoreCase = true) -> "nail_pitting"
            label.equals("Onychogryphosis", ignoreCase = true) -> "onychogryphosis"
            // model_v3 real-data 7-class labels
            label.equals("Beaus_Line", ignoreCase = true) -> "beaus_lines"
            label.equals("Onycholysis", ignoreCase = true) -> "onycholysis"
            label.equals("Terrys_Nail", ignoreCase = true) -> "terrys_nail"
            // Legacy / alternative dataset mappings
            label.contains("Healthy", ignoreCase = true) || label.contains("NORMAL", ignoreCase = true) -> "healthy"
            label.contains("Acral", ignoreCase = true) || label.contains("Melanoma", ignoreCase = true) -> "acral_melanoma"
            label.contains("Melanonychia", ignoreCase = true) -> "melanonychia"
            label.contains("Nail_Lichen_Planus", ignoreCase = true) -> "vertical_ridges"
            label.contains("Onycholysis", ignoreCase = true) -> "onycholysis"
            label.contains("Terry", ignoreCase = true) -> "terrys_nail"
            label.contains("Onychomycosis", ignoreCase = true) ||
                label.contains("Fungal", ignoreCase = true) ||
                label.contains("Fungus", ignoreCase = true) -> "onychomycosis"
            label.contains("Psoriasis", ignoreCase = true) || label.contains("Pitting", ignoreCase = true) -> "nail_pitting"
            label.contains("Onychogryphosis", ignoreCase = true) -> "onychogryphosis"
            label.contains("clubbing", ignoreCase = true) -> "clubbing"
            label.contains("blue", ignoreCase = true) -> "cyanosis"
            label.contains("PALLOR", ignoreCase = true) || label.contains("pale", ignoreCase = true) -> "pale_nail_bed"
            label.contains("DISCOLORATION", ignoreCase = true) -> "onychomycosis"
            label.contains("Beau", ignoreCase = true) -> "beaus_lines"
            label.contains("Koilonychia", ignoreCase = true) || label.contains("Spoon", ignoreCase = true) -> "spoon_nails"
            label.contains("Muehrcke", ignoreCase = true) -> "muehrckes_lines"
            label.contains("Lunula", ignoreCase = true) -> "lunula_abnormality"
            label.contains("Brittle", ignoreCase = true) || label.contains("Fragile", ignoreCase = true) -> "brittle"
            else -> null
        }
    }

    fun mapToCondition(rawLabel: String): String = mapToConditionOrNull(rawLabel) ?: "unknown"

    private fun loadModelFile(context: Context, modelPath: String): MappedByteBuffer {
        context.assets.openFd(modelPath).use { afd ->
            afd.createInputStream().use { inputStream ->
                val fileChannel = inputStream.channel
                return fileChannel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
        }
    }

    private fun loadLabels(context: Context, labelsPath: String): List<String> {
        return try {
            context.assets.open(labelsPath)
                .bufferedReader()
                .useLines { lines ->
                    lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
                }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    internal fun resizeBitmapPreservingAspect(bitmap: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return bitmap

        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()

        val cropped = if (kotlin.math.abs(srcAspect - dstAspect) > 0.05f) {
            if (srcAspect > dstAspect) {
                val cropW = (srcH * dstAspect).toInt().coerceIn(1, srcW)
                val cx = (srcW - cropW) / 2
                Bitmap.createBitmap(bitmap, cx, 0, cropW, srcH)
            } else {
                val cropH = (srcW / dstAspect).toInt().coerceIn(1, srcH)
                val cy = (srcH - cropH) / 2
                Bitmap.createBitmap(bitmap, 0, cy, srcW, cropH)
            }
        } else {
            bitmap
        }

        val scaled = if (cropped.width == dstW && cropped.height == dstH) {
            cropped
        } else {
            Bitmap.createScaledBitmap(cropped, dstW, dstH, true)
        }
        if (cropped !== bitmap && cropped !== scaled) cropped.recycle()
        return scaled
    }

    internal fun resizeBitmapLetterbox(bitmap: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return bitmap
        if (srcW == dstW && srcH == dstH) return bitmap

        val scale = minOf(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        val newW = (srcW * scale).toInt().coerceIn(1, dstW)
        val newH = (srcH * scale).toInt().coerceIn(1, dstH)
        val scaled = if (newW == srcW && newH == srcH) bitmap else Bitmap.createScaledBitmap(bitmap, newW, newH, true)

        return try {
            val canvasBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(canvasBmp)
            canvas.drawColor(android.graphics.Color.rgb(128, 128, 128))
            val left = (dstW - newW) / 2f
            val top = (dstH - newH) / 2f
            canvas.drawBitmap(scaled, left, top, null)
            if (scaled !== bitmap) scaled.recycle()
            canvasBmp
        } catch (_: Throwable) {
            if (scaled !== bitmap) scaled.recycle()
            resizeBitmapPreservingAspect(bitmap, dstW, dstH)
        }
    }

    internal fun applyTemperature(probs: FloatArray, temperature: Float): FloatArray {
        return applyTemperatureAndBias(probs, temperature, FloatArray(0))
    }

    internal fun applyTemperatureAndBias(
        probs: FloatArray,
        temperature: Float,
        classBiases: FloatArray
    ): FloatArray {
        val hasBias = classBiases.size == probs.size && classBiases.any { kotlin.math.abs(it) > 1e-6f }
        if (probs.isEmpty() || (!hasBias && (!temperature.isFinite() || temperature <= 0f || kotlin.math.abs(temperature - 1.0f) < 1e-4f))) {
            return probs
        }
        val t = if (temperature.isFinite() && temperature > 0f) temperature.toDouble() else 1.0
        val logits = DoubleArray(probs.size) { i ->
            val p = probs[i].toDouble().coerceAtLeast(1e-7)
            val b = if (hasBias && classBiases[i].isFinite()) classBiases[i].toDouble() else 0.0
            (ln(p) / t) + b
        }
        val maxLogit = logits.maxOrNull() ?: 0.0
        var sumExp = 0.0
        val exps = DoubleArray(probs.size) { i ->
            val e = exp((logits[i] - maxLogit).coerceIn(-60.0, 60.0))
            sumExp += e
            e
        }
        if (sumExp <= 0.0 || !sumExp.isFinite()) return probs
        return FloatArray(probs.size) { i -> (exps[i] / sumExp).toFloat() }
    }

    internal fun computeNormalizedEntropy(probs: Collection<Float>): Float {
        if (probs.size < 2) return 1.0f
        var h = 0.0
        for (pRaw in probs) {
            val p = pRaw.toDouble().coerceIn(0.0, 1.0)
            if (p > 1e-9) h -= p * ln(p)
        }
        val maxH = ln(probs.size.toDouble())
        return if (maxH > 0.0) (h / maxH).toFloat().coerceIn(0f, 1f) else 1.0f
    }

    internal fun normalizeChannel(value: Int, mode: InputNormalization): Float {
        return when (mode) {
            InputNormalization.MINUS_ONE_TO_ONE -> (value - 127.5f) / 127.5f
            InputNormalization.ZERO_TO_ONE -> value / 255.0f
            InputNormalization.RAW_0_255 -> value.toFloat()
        }
    }

    private fun bitmapToFloatByteBuffer(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        mode: InputNormalization
    ): ByteBuffer {
        val byteBuffer = ByteBuffer.allocateDirect(4 * width * height * 3)
        byteBuffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (pixel in pixels) {
            byteBuffer.putFloat(normalizeChannel((pixel shr 16) and 0xFF, mode))
            byteBuffer.putFloat(normalizeChannel((pixel shr 8) and 0xFF, mode))
            byteBuffer.putFloat(normalizeChannel(pixel and 0xFF, mode))
        }
        byteBuffer.rewind()
        return byteBuffer
    }

    private fun bitmapToUint8ByteBuffer(bitmap: Bitmap, width: Int, height: Int): ByteBuffer {
        val byteBuffer = ByteBuffer.allocateDirect(width * height * 3)
        byteBuffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (pixel in pixels) {
            byteBuffer.put(((pixel shr 16) and 0xFF).toByte())
            byteBuffer.put(((pixel shr 8) and 0xFF).toByte())
            byteBuffer.put((pixel and 0xFF).toByte())
        }
        byteBuffer.rewind()
        return byteBuffer
    }
}
