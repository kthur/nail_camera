package com.example.nailnutri.analysis

import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.UUID

/**
 * D2: Multi-finger sequential scan statistical aggregator.
 *
 * Combines 2..5 individual finger scan results using majority voting (requiring agreement
 * for 2-finger scans too) and canonical nutrient deduplication.
 */
object MultiFingerAggregator {

    private val localizedHighRiskTokens = listOf(
        "흑색종", "melanoma", "acral",
        "흑색선조", "melanonychia",
        "조갑진균", "onychomycosis",
        "조갑박리", "onycholysis",
        "곤봉지", "clubbing"
    )

    private fun isUrgentMelanomaSymptom(symptom: String): Boolean {
        val s = symptom.lowercase()
        return s.contains("흑색종") || s.contains("melanoma") || s.contains("acral")
    }

    private fun isLocalizedHighRiskSymptom(symptom: String): Boolean {
        val s = symptom.lowercase()
        return localizedHighRiskTokens.any { s.contains(it) }
    }

    fun aggregate(results: List<NailAnalysisResult>): NailAnalysisResult {
        if (results.isEmpty()) {
            return NailClassifier.buildResultForCondition("healthy", "multi_finger_empty")
        }
        if (results.size == 1) {
            return results.first()
        }

        val count = results.size
        // Require at least 2 agreeing fingers for systemic/general findings (2->2, 3..4->2, 5->3)
        val minVotes = if (count >= 3) (count + 1) / 2 else 2

        // 1. Aggregate symptoms by frequency; NEVER drop localized high-risk lesions (e.g. melanoma on 1/5 digits)
        val symptomCounts = linkedMapOf<String, Int>()
        val symptomBestConf = mutableMapOf<String, Float>()
        for (res in results) {
            val conf = res.confidence ?: 0.5f
            for (sym in res.symptoms.distinct()) {
                symptomCounts[sym] = (symptomCounts[sym] ?: 0) + 1
                symptomBestConf[sym] = maxOf(symptomBestConf[sym] ?: 0f, conf)
            }
        }

        val urgentLocalizedResults = results.filter { res ->
            res.symptoms.any { isLocalizedHighRiskSymptom(it) }
        }
        val melanomaResults = results.filter { res ->
            res.symptoms.any { isUrgentMelanomaSymptom(it) }
        }

        val retainedHighRiskSymptoms = symptomCounts.entries
            .filter { (sym, votes) ->
                isLocalizedHighRiskSymptom(sym) && (
                    isUrgentMelanomaSymptom(sym) ||
                        votes >= 1 && (symptomBestConf[sym] ?: 0f) >= 0.35f
                    )
            }
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { isUrgentMelanomaSymptom(it.key) }
                    .thenByDescending { it.value }
                    .thenByDescending { symptomBestConf[it.key] ?: 0f }
            )
            .map { (sym, votes) ->
                if (isUrgentMelanomaSymptom(sym)) {
                    "⚠️ [단일 손가락 우선 경고] $sym ($votes/$count 손가락)"
                } else {
                    "[국소 병변 감지] $sym ($votes/$count 손가락)"
                }
            }

        val generalMajoritySymptoms = symptomCounts.entries
            .filter { (sym, votes) -> !isLocalizedHighRiskSymptom(sym) && votes >= minVotes }
            .sortedByDescending { it.value }
            .map { "${it.key} (${it.value}/$count 손가락)" }

        val majoritySymptoms = (retainedHighRiskSymptoms + generalMajoritySymptoms).ifEmpty {
            listOf("손가락 간 소견 불일치 — 재스캔 권장 (${symptomCounts.maxByOrNull { it.value }?.key ?: "특이사항 없음"})")
        }

        // 2. Aggregate deficient nutrients using canonical taxonomy key to merge label variants
        val nutrientBuckets = linkedMapOf<String, MutableList<NutrientDetail>>()
        val highRiskNutrientKeys = mutableSetOf<String>()
        for (res in results) {
            val resIsLocalizedRisk = res.symptoms.any { isLocalizedHighRiskSymptom(it) }
            val resConf = res.confidence ?: 0.5f
            val seenInFinger = mutableSetOf<String>()
            for (nut in res.deficientNutrients) {
                val key = NutritionTaxonomy.primaryKey(nut.name)
                if (seenInFinger.add(key)) {
                    nutrientBuckets.getOrPut(key) { mutableListOf() }.add(nut)
                    if (resIsLocalizedRisk && resConf >= 0.35f) {
                        highRiskNutrientKeys.add(key)
                    }
                }
            }
        }

        val aggregatedDeficient = nutrientBuckets.entries
            .filter { (key, list) -> list.size >= minVotes || key in highRiskNutrientKeys }
            .sortedByDescending { it.value.size }
            .map { (key, list) ->
                val avgWeight = list.map { NutritionTaxonomy.parseSeverity(it.severity).score }.average()
                val aggSeverity = when {
                    avgWeight >= 2.5 -> "Severe"
                    avgWeight >= 1.5 -> "Moderate"
                    else -> "Mild"
                }
                val rep = list.first()
                val tag = if (list.size < minVotes && key in highRiskNutrientKeys) {
                    "[국소 병변 감지 ${list.size}/$count]"
                } else {
                    "[${list.size}/$count 손가락 공통 감지]"
                }
                NutrientDetail(
                    name = rep.name,
                    severity = aggSeverity,
                    symptomExplanation = "$tag ${rep.symptomExplanation}",
                    recommendedFoods = list.flatMap { it.recommendedFoods }.distinct()
                )
            }

        // 3. Aggregate sufficient nutrients (exclude those flagged as deficient by canonical key)
        val deficientKeys = aggregatedDeficient.map { NutritionTaxonomy.primaryKey(it.name) }.toSet()
        val sufficientMap = linkedMapOf<String, SufficientNutrientDetail>()
        for (res in results) {
            for (suf in res.sufficientNutrients) {
                val key = NutritionTaxonomy.primaryKey(suf.name)
                if (key !in deficientKeys && key !in sufficientMap) {
                    sufficientMap[key] = suf
                }
            }
        }

        // 4. Average confidence and prefer highest-risk (or highest-confidence) representative imagePath
        val confidences = results.mapNotNull { it.confidence }
        val avgConfidence = if (confidences.isNotEmpty()) {
            confidences.average().toFloat()
        } else {
            null
        }
        val bestRep = melanomaResults.maxByOrNull { it.confidence ?: 0f }
            ?: urgentLocalizedResults.maxByOrNull { it.confidence ?: 0f }
            ?: results.maxByOrNull { it.confidence ?: 0f }
            ?: results.first()

        val advice = when {
            melanomaResults.isNotEmpty() -> {
                "⚠️ 주의: 전체 ${count}개 중 ${melanomaResults.size}개 손가락에서 말단 흑자성 흑색종 의심 패턴이 감지되었습니다. " +
                    "흑색종은 단일 손가락에만 나타날 수 있으므로 다수결로 배제하지 않았습니다. 즉시 피부과 전문의의 정밀 진찰(더모스코피)을 받으세요."
            }
            urgentLocalizedResults.isNotEmpty() -> {
                val riskSummary = urgentLocalizedResults.flatMap { it.symptoms }.filter { isLocalizedHighRiskSymptom(it) }.distinct().joinToString(", ")
                "총 ${count}개 손가락 중 일부(${urgentLocalizedResults.size}개)에서 국소 병변 의심 소견($riskSummary)이 확인되었습니다. " +
                    "국소 질환은 한두 손가락에서만 시작될 수 있으므로 피부과 전문의 상담을 권장합니다."
            }
            aggregatedDeficient.isNotEmpty() -> {
                val names = aggregatedDeficient.joinToString(", ") { it.name }
                "총 ${count}개 손가락 연속 스캔 통계 분석 결과, 다수의 손가락에서 공통적으로 $names 결핍 징후가 확인되었습니다. 단일 손가락 오차를 배제한 종합 결과이므로 해당 영양소 보충을 권장합니다."
            }
            count == 2 && results.any { it.deficientNutrients.isNotEmpty() } -> {
                "두 손가락 분석 결과가 서로 일치하지 않았습니다. 정확한 평가를 위해 3~5개 손가락을 같은 조명에서 추가 스캔해 주세요."
            }
            else -> {
                "총 ${count}개 손가락 연속 스캔 통계 분석 결과, 반복적으로 나타나는 특이 결핍 징후가 없으며 전반적인 손톱 건강 상태가 양호합니다."
            }
        }

        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = bestRep.imagePath,
            symptoms = majoritySymptoms,
            deficientNutrients = aggregatedDeficient,
            sufficientNutrients = sufficientMap.values.toList(),
            overallAdvice = advice,
            symptomRegions = bestRep.symptomRegions,
            confidence = avgConfidence
        )
    }

    internal fun severityScore(severity: String): Int = when (NutritionTaxonomy.parseSeverity(severity)) {
        SeverityLevel.SEVERE -> 3
        SeverityLevel.MODERATE -> 2
        SeverityLevel.MILD -> 1
        SeverityLevel.NONE -> 0
    }
}
