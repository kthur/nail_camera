package com.example.nailnutri.analysis

import android.content.Context
import android.graphics.Bitmap
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

object GemmaAnalyzer {

    @Serializable
    private data class GemmaJsonResult(
        val symptoms: List<String> = emptyList(),
        val deficientNutrients: List<GemmaNutrientDetail> = emptyList(),
        val sufficientNutrients: List<GemmaSufficientDetail> = emptyList(),
        val overallAdvice: String = ""
    )

    @Serializable
    private data class GemmaNutrientDetail(
        val name: String,
        val severity: String,
        val symptomExplanation: String,
        val recommendedFoods: List<String> = emptyList()
    )

    @Serializable
    private data class GemmaSufficientDetail(
        val name: String,
        val symptomExplanation: String,
        val role: String
    )

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private var cachedLlmInference: LlmInference? = null
    private var cachedModelPath: String? = null

    @Synchronized
    private fun getLlmInference(context: Context, modelPath: String): LlmInference {
        val modelFile = File(modelPath)
        if (!modelFile.exists()) {
            throw Exception("Gemma model file not found at: $modelPath. Please verify the path in Settings.")
        }

        if (cachedLlmInference != null && cachedModelPath == modelPath) {
            return cachedLlmInference!!
        }

        try {
            cachedLlmInference?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(1024)
            .build()

        val inference = LlmInference.createFromOptions(context.applicationContext, options)
        cachedLlmInference = inference
        cachedModelPath = modelPath
        return inference
    }

    @Synchronized
    fun release() {
        try {
            cachedLlmInference?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            cachedLlmInference = null
            cachedModelPath = null
        }
    }

    suspend fun analyzeNail(
        context: Context,
        bitmap: Bitmap,
        modelPath: String,
        imagePath: String,
        isAlreadyCropped: Boolean = false,
        tflitePredictions: List<Pair<String, Float>> = emptyList(),
        qualitySummary: String? = null
    ): NailAnalysisResult = withContext(Dispatchers.IO) {
        val features = if (isAlreadyCropped) {
            NailFeatureExtractor.extractCropped(bitmap)
        } else {
            NailFeatureExtractor.extract(bitmap)
        }
        val detectedSymptoms = features.toSymptomList()
        val featureDescription = features.toKoreanDescription()
        val resolvedPredictions = if (tflitePredictions.isNotEmpty()) {
            tflitePredictions
        } else {
            NailClassifier.predictProbabilities(bitmap, context, isAlreadyCropped)
        }
        val melanomaPrior = resolvedPredictions
            .filter { TFLiteClassifier.mapToConditionOrNull(it.first) == "acral_melanoma" }
            .sumOf { it.second.toDouble() }
            .toFloat()

        val prompt = buildPrompt(detectedSymptoms, featureDescription, resolvedPredictions, qualitySummary)

        try {
            val llm = getLlmInference(context, modelPath)
            val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTemperature(0.2f)
                .build()
            val responseText = LlmInferenceSession.createFromOptions(llm, sessionOptions).use { session ->
                session.addQueryChunk(prompt)
                session.generateResponse()
            }
            if (responseText.isNullOrBlank()) {
                throw Exception("Received empty response from Gemma model.")
            }

            val cleanJson = cleanJsonResponse(responseText)
            val parsed = jsonParser.decodeFromString<GemmaJsonResult>(cleanJson)

            val tfliteForcesReferral = melanomaPrior >= NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD
            val sanitizedDeficient = if (tfliteForcesReferral) {
                emptyList()
            } else {
                parsed.deficientNutrients
                    .filter { NutritionTaxonomy.parseSeverity(it.severity) != SeverityLevel.NONE }
                    .map {
                        val normalizedSev = when (NutritionTaxonomy.parseSeverity(it.severity)) {
                            SeverityLevel.SEVERE -> "Severe"
                            SeverityLevel.MODERATE -> "Moderate"
                            SeverityLevel.MILD -> "Mild"
                            SeverityLevel.NONE -> "None"
                        }
                        NutrientDetail(it.name, normalizedSev, it.symptomExplanation, it.recommendedFoods)
                    }
            }

            val advice = if (tfliteForcesReferral) {
                "⚠️ 온디바이스 비전 모델에서 흑색종 의심 신호(${(melanomaPrior * 100).toInt()}%)가 감지되었습니다. 영양제 복용 대신 즉시 피부과 전문의 진료를 받으세요.\n\n${parsed.overallAdvice}"
            } else {
                parsed.overallAdvice
            }

            NailAnalysisResult(
                id = UUID.randomUUID().toString(),
                date = DateUtils.nowFormatted(),
                imagePath = imagePath,
                symptoms = if (tfliteForcesReferral) {
                    listOf("말단 흑자성 흑색종 의심 병변 (온디바이스 확률 ${(melanomaPrior * 100).toInt()}%)") + parsed.symptoms
                } else if (parsed.symptoms.isNotEmpty()) {
                    parsed.symptoms
                } else {
                    detectedSymptoms
                },
                deficientNutrients = sanitizedDeficient,
                sufficientNutrients = if (tfliteForcesReferral) emptyList() else parsed.sufficientNutrients.map {
                    SufficientNutrientDetail(it.name, it.symptomExplanation, it.role)
                },
                overallAdvice = advice,
                confidence = resolvedPredictions.firstOrNull()?.second?.coerceIn(0f, 1f)
            )
        } catch (e: Exception) {
            createFallbackResult(features, detectedSymptoms, imagePath, resolvedPredictions)
        }
    }

    private fun buildPrompt(
        symptoms: List<String>,
        featureDescription: String,
        tflitePredictions: List<Pair<String, Float>>,
        qualitySummary: String?
    ): String {
        val symptomsStr = symptoms.joinToString(", ")
        val tfliteBlock = GeminiAnalyzer.formatTflitePrior(tflitePredictions)
        val qualityBlock = qualitySummary?.takeIf { it.isNotBlank() }?.let { "Capture quality telemetry: $it\n" } ?: ""
        return """
            You are a professional fingernail analysis assistant. Generate nutritional assessments based on calibrated vision model probabilities and extracted nail image features.

            $qualityBlock$tfliteBlock
            The on-device image analyzer detected the following nail features:
            $featureDescription

            Derived symptom tags: $symptomsStr

            Based strictly on the vision probabilities and image features:
            1. Identify likely nutrient deficiencies with severity ("Severe", "Moderate", "Mild", or "None"). For melanonychia, acral melanoma, or onychomycosis, explicitly advise dermatologist evaluation and NEVER attribute suspected melanoma to vitamin deficiency.
            2. Identify key nutrients that appear sufficient.
            3. Provide concise overall advice in Korean.

            Return strictly valid JSON without any extra text or markdown:
            {
              "symptoms": ["Korean symptom descriptions matching the features"],
              "deficientNutrients": [
                {
                  "name": "Nutrient Name in Korean",
                  "severity": "Severe" or "Moderate" or "Mild" or "None",
                  "symptomExplanation": "Explanation linking feature to deficiency in Korean",
                  "recommendedFoods": ["Food 1", "Food 2"]
                }
              ],
              "sufficientNutrients": [
                {
                  "name": "Nutrient Name in Korean",
                  "symptomExplanation": "Positive indicator explanation in Korean",
                  "role": "Role of this nutrient in nail health in Korean"
                }
              ],
              "overallAdvice": "General advice text in Korean"
            }
        """.trimIndent()
    }

    internal fun cleanJsonResponse(response: String): String {
        return GeminiAnalyzer.extractJsonObject(response)
    }

    /**
     * Unified fallback reusing NailClassifier.conditionRegistry for all recognized conditions
     * (including Beau's lines, lunula abnormality, onychomycosis, melanonychia, and pale nail bed).
     */
    private fun createFallbackResult(
        features: NailFeatures,
        symptoms: List<String>,
        imagePath: String,
        tflitePredictions: List<Pair<String, Float>> = emptyList()
    ): NailAnalysisResult {
        val topLabel = tflitePredictions.firstOrNull()?.first
        val topProb = tflitePredictions.firstOrNull()?.second
        val mappedTop = topLabel?.let { TFLiteClassifier.mapToConditionOrNull(it) }
        val melanomaProb = tflitePredictions
            .filter { TFLiteClassifier.mapToConditionOrNull(it.first) == "acral_melanoma" }
            .sumOf { it.second.toDouble() }
            .toFloat()
        if (melanomaProb >= NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD) {
            return NailClassifier.buildResultForCondition("acral_melanoma", imagePath).copy(confidence = melanomaProb)
        }
        if (mappedTop != null && topProb != null && topProb >= 0.45f) {
            return NailClassifier.buildResultForCondition(mappedTop, imagePath).copy(confidence = topProb)
        }

        val dateStr = DateUtils.nowFormatted()
        val activeKeys = buildList {
            if (features.hasMelanonychia) add("melanonychia")
            if (features.hasOnychomycosis) add("onychomycosis")
            if (features.hasBeausLines) add("beaus_lines")
            if (features.hasLunulaAbnormality) add("lunula_abnormality")
            if (features.isDarkEdges) add("spoon_nails")
            if ((features.isPale || features.isLowRedness) && !features.isDarkEdges) add("pale_nail_bed")
            if (features.hasWhiteSpots) add("white_spots")
            if (features.isUnevenTexture) add("vertical_ridges")
        }

        val profiles = if (activeKeys.isEmpty()) {
            listOfNotNull(NailClassifier.getConditionProfile("healthy"))
        } else {
            activeKeys.mapNotNull { NailClassifier.getConditionProfile(it) }
        }

        val seenDef = mutableSetOf<String>()
        val def = profiles.flatMap { p -> p.deficientNutrients.filter { seenDef.add(it.name) } }
        val seenSuf = mutableSetOf<String>()
        val suf = profiles.flatMap { p -> p.sufficientNutrients.filter { seenSuf.add(it.name) } }
        val advice = profiles.joinToString("\n\n") { it.overallAdvice }
            .ifBlank { "온디바이스 Gemma 모델을 활용해 영양 상태를 분석하였습니다." } +
            " (Gemma On-Device Local Parse Mode)"

        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = dateStr,
            imagePath = imagePath,
            symptoms = symptoms,
            deficientNutrients = def,
            sufficientNutrients = suf,
            overallAdvice = advice
        )
    }
}
