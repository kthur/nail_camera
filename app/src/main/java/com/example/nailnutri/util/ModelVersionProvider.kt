package com.example.nailnutri.util

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ModelAssetConfig(
    val modelPath: String,
    val labelsPath: String,
    val inputNormalization: String = "MINUS_ONE_TO_ONE",
    val temperature: Float = 1.0f,
    val classBiases: FloatArray = FloatArray(0),
    val recommendedThresholds: Map<String, Float> = emptyMap(),
    val resizeMode: String = "CENTER_CROP",
    val oodMaxProbThreshold: Float = 0.30f
)

/**
 * Returns the filename and calibration sidecar metadata of the TFLite model asset.
 * Defaults to nail_classifier.tflite (6-class [1,224,224,3] -> [1,6]) because
 * legacy model_v2.tflite in assets had a 1-class [1,1] output mismatch.
 */
object ModelVersionProvider {
    const val DEFAULT_MODEL_PATH = "nail_classifier.tflite"
    const val DEFAULT_LABELS_PATH = "nail_classifier.txt"

    private val jsonParser = Json { ignoreUnknownKeys = true }

    fun getModelPath(context: Context): String = getModelConfig(context).modelPath

    fun getLabelsPath(context: Context): String = getModelConfig(context).labelsPath

    fun getModelConfig(context: Context): ModelAssetConfig {
        return try {
            val version = context.assets.open("model_version.txt").bufferedReader().use { it.readText() }
                .trim('\uFEFF', ' ', '\t', '\r', '\n')
            if (version.isNotEmpty() && version != "v1" && version != "default") {
                val modelPath = "model_$version.tflite"
                // Require matching sidecar label file for versioned models so output classes stay aligned
                val versionedLabels = "model_$version.txt"
                context.assets.openFd(modelPath).close()
                val labelsPath = try {
                    context.assets.open(versionedLabels).close()
                    versionedLabels
                } catch (_: Exception) {
                    DEFAULT_LABELS_PATH
                }
                val normMode = try {
                    context.assets.open("model_${version}_norm.txt").bufferedReader().use { it.readText().trim() }
                        .ifEmpty { "MINUS_ONE_TO_ONE" }
                } catch (_: Exception) {
                    "MINUS_ONE_TO_ONE"
                }
                val sidecarTemp = readOptionalTemperature(context, "model_${version}_temp.txt")
                val calMeta = readOptionalCalibration(context, "model_${version}_calibration.json")
                ModelAssetConfig(
                    modelPath = modelPath,
                    labelsPath = labelsPath,
                    inputNormalization = normMode,
                    temperature = calMeta.temperature ?: sidecarTemp,
                    classBiases = calMeta.classBiases,
                    recommendedThresholds = calMeta.recommendedThresholds,
                    resizeMode = calMeta.resizeMode,
                    oodMaxProbThreshold = calMeta.oodMaxProbThreshold
                )
            } else {
                val defaultTemp = readOptionalTemperature(context, "nail_classifier_temp.txt")
                val calMeta = readOptionalCalibration(context, "nail_classifier_calibration.json")
                ModelAssetConfig(
                    modelPath = DEFAULT_MODEL_PATH,
                    labelsPath = DEFAULT_LABELS_PATH,
                    inputNormalization = "MINUS_ONE_TO_ONE",
                    temperature = calMeta.temperature ?: defaultTemp,
                    classBiases = calMeta.classBiases,
                    recommendedThresholds = calMeta.recommendedThresholds,
                    resizeMode = calMeta.resizeMode,
                    oodMaxProbThreshold = calMeta.oodMaxProbThreshold
                )
            }
        } catch (_: Exception) {
            ModelAssetConfig(DEFAULT_MODEL_PATH, DEFAULT_LABELS_PATH, "MINUS_ONE_TO_ONE", 1.0f)
        }
    }

    internal data class CalibrationMetadata(
        val temperature: Float? = null,
        val classBiases: FloatArray = FloatArray(0),
        val recommendedThresholds: Map<String, Float> = emptyMap(),
        val resizeMode: String = "CENTER_CROP",
        val oodMaxProbThreshold: Float = 0.30f
    )

    internal fun parseCalibrationJson(rawJson: String): CalibrationMetadata {
        return try {
            val root = jsonParser.parseToJsonElement(rawJson).jsonObject
            val temp = root["temperature"]?.jsonPrimitive?.floatOrNull
                ?.takeIf { it.isFinite() && it in 0.1f..10.0f }

            val biases = root["class_biases"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.floatOrNull?.takeIf { v -> v.isFinite() } }
                ?.toFloatArray()
                ?: FloatArray(0)

            val thresholds = mutableMapOf<String, Float>()
            root["recommended_thresholds"]?.jsonObject?.forEach { (k, v) ->
                val th = v.jsonPrimitive.floatOrNull
                if (th != null && th.isFinite() && th in 0.10f..0.95f) {
                    thresholds[k.trim().lowercase()] = th
                }
            }

            val resizeMode = root["resize_mode"]?.jsonPrimitive?.content
                ?.trim()?.uppercase()
                ?.takeIf { it == "LETTERBOX" || it == "CENTER_CROP" }
                ?: "CENTER_CROP"

            val oodThreshold = root["ood_max_prob_threshold"]?.jsonPrimitive?.floatOrNull
                ?.takeIf { it.isFinite() && it in 0.10f..0.80f }
                ?: 0.30f

            CalibrationMetadata(
                temperature = temp,
                classBiases = biases,
                recommendedThresholds = thresholds,
                resizeMode = resizeMode,
                oodMaxProbThreshold = oodThreshold
            )
        } catch (_: Throwable) {
            CalibrationMetadata()
        }
    }

    private fun readOptionalCalibration(context: Context, assetPath: String): CalibrationMetadata {
        return try {
            val raw = context.assets.open(assetPath).bufferedReader().use { it.readText() }
            parseCalibrationJson(raw)
        } catch (_: Exception) {
            CalibrationMetadata()
        }
    }

    private fun readOptionalTemperature(context: Context, assetPath: String): Float {
        return try {
            val parsed = context.assets.open(assetPath).bufferedReader().use { it.readText().trim() }.toFloatOrNull()
            if (parsed != null && parsed.isFinite() && parsed in 0.1f..10.0f) parsed else 1.0f
        } catch (_: Exception) {
            1.0f
        }
    }
}
