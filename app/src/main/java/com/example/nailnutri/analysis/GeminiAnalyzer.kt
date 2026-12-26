package com.example.nailnutri.analysis

import android.graphics.Bitmap
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content
import com.google.ai.client.generativeai.type.generationConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

object GeminiAnalyzer {

    @Serializable
    private data class GeminiJsonResult(
        val symptoms: List<String> = emptyList(),
        val deficientNutrients: List<GeminiNutrientDetail> = emptyList(),
        val sufficientNutrients: List<GeminiSufficientDetail> = emptyList(),
        val overallAdvice: String = "",
        val confidence: Float? = null,
        val urgentDermatologyReferral: Boolean = false
    )

    @Serializable
    private data class GeminiNutrientDetail(
        val name: String,
        val severity: String,
        val symptomExplanation: String,
        val recommendedFoods: List<String> = emptyList()
    )

    @Serializable
    private data class GeminiSufficientDetail(
        val name: String,
        val symptomExplanation: String,
        val role: String
    )

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    suspend fun analyzeNail(
        bitmap: Bitmap,
        apiKey: String,
        imagePath: String,
        isAlreadyCropped: Boolean = false,
        tflitePredictions: List<Pair<String, Float>> = emptyList(),
        qualitySummary: String? = null,
        modelName: String = DEFAULT_MODEL_NAME
    ): NailAnalysisResult = withContext(Dispatchers.IO) {
        val resizedBitmap = resizeBitmap(bitmap, 1600)
        val cvFeatures = if (isAlreadyCropped) {
            NailFeatureExtractor.extractCropped(resizedBitmap)
        } else {
            NailFeatureExtractor.extract(resizedBitmap)
        }
        val cvSummary = cvFeatures.toKoreanDescription()
        val tfliteSection = formatTflitePrior(tflitePredictions)
        val qualitySection = qualitySummary?.takeIf { it.isNotBlank() }?.let { "Capture quality telemetry: $it\n" } ?: ""
        val melanomaPrior = tflitePredictions
            .filter { TFLiteClassifier.mapToConditionOrNull(it.first) == "acral_melanoma" }
            .sumOf { it.second.toDouble() }
            .toFloat()

        val model = GenerativeModel(
            modelName = modelName,
            apiKey = apiKey,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                temperature = 0.1f
            }
        )

        val prompt = """
            You are an expert clinical nutritional and dermatological screening assistant specializing in fingernail biometrics.
            Analyze this fingernail image step-by-step and cross-check with BOTH the calibrated on-device TFLite vision model probabilities and the auxiliary CV measurements below.
            Treat CV numbers as auxiliary hints (lighting, glare, or nail polish can distort them) — trust clear visual evidence and calibrated model priors carefully.

            $qualitySection$tfliteSection
            On-device CV auxiliary measurements (white-balanced):
            $cvSummary

            Diagnostic procedure:
            1. Quality Check: Verify focus, lighting, glare, and whether a bare fingernail (no nail polish/gel) is clearly visible. If uncertain or non-nail, explicitly say so in symptoms and lower confidence accordingly.
            2. Surface & Texture: Check for vertical ridges (aging / B12 / Mg), nail pitting, horizontal grooves (Beau's lines), or splitting/brittleness (biotin).
            3. Discoloration & Pigmentation: Check for leukonychia (white spots), yellow-brown distal thickening (onychomycosis), distal separation (onycholysis), Terry's nail, or dark longitudinal pigmented bands (melanonychia / subungual melanoma warning).
            4. Shape & Nail Bed Color: Check for concave spooning (koilonychia / iron), clubbing, cyanosis, pale nail bed, or lunula discoloration.
            5. Safety Rule: If melanoma/Hutchinson's sign, severe clubbing, cyanosis, or suspected fungal infection is visible (or if the on-device TFLite acral melanoma prior is >= 0.20), set "urgentDermatologyReferral": true and prioritize seeing a dermatologist/physician over supplement suggestions. Never attribute suspected melanoma primarily to vitamin deficiency.

            Output strictly valid JSON matching this schema (no markdown fences, no commentary):
            {
              "symptoms": ["Korean symptom descriptions"],
              "deficientNutrients": [
                {
                  "name": "Nutrient Name in Korean (e.g., 철분 (Iron), 아연 (Zinc), 비오틴 (Biotin))",
                  "severity": "Severe" | "Moderate" | "Mild" | "None",
                  "symptomExplanation": "Clinical correlation in Korean",
                  "recommendedFoods": ["Food 1", "Food 2", "Food 3"]
                }
              ],
              "sufficientNutrients": [
                {
                  "name": "Nutrient Name in Korean",
                  "symptomExplanation": "Reason it appears sufficient in Korean",
                  "role": "Biological role in Korean"
                }
              ],
              "overallAdvice": "Clear professional guidance in Korean",
              "confidence": 0.0,
              "urgentDermatologyReferral": false
            }
        """.trimIndent()

        val inputContent = content {
            image(resizedBitmap)
            text(prompt)
        }

        try {
            val response = model.generateContent(inputContent)
            val rawText = response.text ?: throw Exception("Empty response from AI model")
            val jsonText = extractJsonObject(rawText)
            val parsed = jsonParser.decodeFromString<GeminiJsonResult>(jsonText)

            val tfliteForcesReferral = melanomaPrior >= NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD
            val urgentReferral = parsed.urgentDermatologyReferral || tfliteForcesReferral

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

            val fusedSymptoms = buildList {
                addAll(parsed.symptoms)
                if (tfliteForcesReferral && none { it.contains("흑색종") || it.contains("피부과") }) {
                    add("말단 흑자성 흑색종 의심 보조 경고 (온디바이스 확률 ${(melanomaPrior * 100).toInt()}%)")
                }
            }.ifEmpty { listOf("특이사항 없음 (건강함)") }

            val advice = if (urgentReferral && !parsed.overallAdvice.contains("피부과") && !parsed.overallAdvice.contains("전문의")) {
                "⚠️ 이상 색소/형태 변화 가능성이 감지되었습니다. 반드시 피부과 또는 전문의의 정밀 진찰을 우선 받으세요.\n\n${parsed.overallAdvice}"
            } else if (tfliteForcesReferral) {
                "⚠️ 온디바이스 비전 모델에서 흑색종 의심 신호(${(melanomaPrior * 100).toInt()}%)가 함께 감지되어 영양 결핍 추정을 보류합니다. 즉시 피부과 전문의의 정밀 진찰(더모스코피)을 받으세요.\n\n${parsed.overallAdvice}"
            } else {
                parsed.overallAdvice
            }

            val fusedConfidence = fuseConfidence(parsed.confidence, tflitePredictions)

            NailAnalysisResult(
                id = UUID.randomUUID().toString(),
                date = DateUtils.nowFormatted(),
                imagePath = imagePath,
                symptoms = fusedSymptoms,
                deficientNutrients = sanitizedDeficient,
                sufficientNutrients = if (tfliteForcesReferral) emptyList() else parsed.sufficientNutrients.map {
                    SufficientNutrientDetail(it.name, it.symptomExplanation, it.role)
                },
                overallAdvice = advice,
                confidence = fusedConfidence
            )
        } catch (e: Exception) {
            throw Exception("Analysis failed: ${e.localizedMessage ?: "Unknown error"}")
        } finally {
            if (resizedBitmap !== bitmap) resizedBitmap.recycle()
        }
    }

    const val DEFAULT_MODEL_NAME = "gemini-2.5-flash"

    internal fun formatTflitePrior(predictions: List<Pair<String, Float>>): String {
        if (predictions.isEmpty()) return ""
        val lines = predictions.take(5).joinToString("\n") { (label, prob) ->
            "  - $label: ${String.format(java.util.Locale.US, "%.1f%%", prob * 100f)}"
        }
        return "Calibrated on-device TFLite vision model top predictions:\n$lines\n"
    }

    internal fun fuseConfidence(vlmConfidence: Float?, tflitePredictions: List<Pair<String, Float>>): Float? {
        val vlm = vlmConfidence?.coerceIn(0f, 1f)
        val tfliteTop = tflitePredictions.firstOrNull()?.second?.coerceIn(0f, 1f)
        return when {
            vlm != null && tfliteTop != null -> (vlm * 0.65f + tfliteTop * 0.35f).coerceIn(0f, 1f)
            vlm != null -> vlm
            tfliteTop != null -> tfliteTop
            else -> null
        }
    }

    internal fun extractJsonObject(response: String): String {
        var clean = response.trim()
        if (clean.startsWith("```json")) {
            clean = clean.substringAfter("```json")
        } else if (clean.startsWith("```")) {
            clean = clean.substringAfter("```")
        }
        if (clean.endsWith("```")) {
            clean = clean.substringBeforeLast("```")
        }
        clean = clean.trim()
        val firstBrace = clean.indexOf('{')
        val lastBrace = clean.lastIndexOf('}')
        return if (firstBrace >= 0 && lastBrace > firstBrace) {
            clean.substring(firstBrace, lastBrace + 1)
        } else {
            clean
        }
    }

    private fun resizeBitmap(source: Bitmap, maxDimension: Int): Bitmap {
        val width = source.width
        val height = source.height
        val newWidth: Int
        val newHeight: Int

        if (width > height) {
            if (width <= maxDimension) return source
            newWidth = maxDimension
            newHeight = (height * (maxDimension.toFloat() / width.toFloat())).toInt().coerceAtLeast(1)
        } else {
            if (height <= maxDimension) return source
            newHeight = maxDimension
            newWidth = (width * (maxDimension.toFloat() / height.toFloat())).toInt().coerceAtLeast(1)
        }

        return Bitmap.createScaledBitmap(source, newWidth, newHeight, true)
    }
}
