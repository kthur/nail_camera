package com.example.nailnutri.data

import java.util.Locale

enum class SeverityLevel(val score: Int, val penalty: Int, val labelKo: String) {
    NONE(0, 0, "양호"),
    MILD(1, 5, "경미"),
    MODERATE(2, 10, "주의"),
    SEVERE(3, 18, "심각")
}

enum class NutrientId {
    IRON,
    ZINC,
    BIOTIN,
    CALCIUM,
    MAGNESIUM,
    PROTEIN,
    VITAMIN_A,
    VITAMIN_B,
    VITAMIN_B1,
    VITAMIN_B2,
    VITAMIN_B6,
    VITAMIN_B12,
    VITAMIN_C,
    VITAMIN_D,
    VITAMIN_E,
    FOLATE,
    OMEGA_3,
    POTASSIUM,
    PROBIOTICS,
    LUTEIN,
    ANTIOXIDANTS,
    SELENIUM,
    HYDRATION,
    MULTIVITAMIN
}

object NutritionTaxonomy {

    fun parseSeverity(raw: String?): SeverityLevel {
        val norm = raw?.trim()?.lowercase(Locale.ROOT) ?: return SeverityLevel.NONE
        return when {
            norm in setOf("severe", "high", "critical") ||
                norm.contains("심각") || norm.contains("높음") -> SeverityLevel.SEVERE
            norm in setOf("moderate", "medium", "warn", "warning") ||
                norm.contains("중간") || norm.contains("주의") || norm.contains("보통") -> SeverityLevel.MODERATE
            norm in setOf("mild", "low") ||
                norm.contains("경미") || norm.contains("낮음") -> SeverityLevel.MILD
            norm in setOf("none", "normal", "optimal", "") ||
                norm.contains("양호") || norm.contains("정상") -> SeverityLevel.NONE
            else -> SeverityLevel.MODERATE
        }
    }

    fun severityToChartLevel(raw: String?): Int = when (parseSeverity(raw)) {
        SeverityLevel.SEVERE -> 2
        SeverityLevel.MODERATE, SeverityLevel.MILD -> 1
        SeverityLevel.NONE -> 0
    }

    fun severityLabelKo(raw: String?): String = when (parseSeverity(raw)) {
        SeverityLevel.SEVERE -> "심각 결핍"
        SeverityLevel.MODERATE -> "보충 필요"
        SeverityLevel.MILD -> "경미 결핍"
        SeverityLevel.NONE -> "양호"
    }

    fun canonicalNutrientIds(rawName: String): Set<NutrientId> {
        val lower = rawName.lowercase(Locale.ROOT)
        val compact = lower.replace(" ", "")
        val ids = linkedSetOf<NutrientId>()

        if (compact.contains("철분") || lower.contains("iron") || compact.contains("헴철")) ids.add(NutrientId.IRON)
        if (compact.contains("아연") || lower.contains("zinc")) ids.add(NutrientId.ZINC)
        if (compact.contains("비오틴") || lower.contains("biotin") || compact.contains("비타민b7")) ids.add(NutrientId.BIOTIN)
        if (compact.contains("칼슘") || lower.contains("calcium")) ids.add(NutrientId.CALCIUM)
        if (compact.contains("마그네슘") || lower.contains("magnesium")) ids.add(NutrientId.MAGNESIUM)
        if (compact.contains("단백질") || compact.contains("아미노산") || compact.contains("케라틴") || lower.contains("protein") || lower.contains("keratin")) ids.add(NutrientId.PROTEIN)
        if (compact.contains("비타민a") || lower.contains("vitamin a") || compact.contains("vitamina") || compact.contains("레티놀")) ids.add(NutrientId.VITAMIN_A)
        if (compact.contains("비타민b12") || lower.contains("b12") || lower.contains("cobalamin")) ids.add(NutrientId.VITAMIN_B12)
        if (compact.contains("비타민b6") || lower.contains("b6")) ids.add(NutrientId.VITAMIN_B6)
        if (compact.contains("비타민b2") || lower.contains("b2") || compact.contains("리보플라빈")) ids.add(NutrientId.VITAMIN_B2)
        if (compact.contains("비타민b1") || (lower.contains("b1") && !lower.contains("b12")) || compact.contains("티아민")) ids.add(NutrientId.VITAMIN_B1)
        if (compact.contains("비타민b군") || compact.contains("b군") || (compact.contains("비타민b") && ids.none { it in setOf(NutrientId.VITAMIN_B1, NutrientId.VITAMIN_B2, NutrientId.VITAMIN_B6, NutrientId.VITAMIN_B12, NutrientId.BIOTIN) })) ids.add(NutrientId.VITAMIN_B)
        if (compact.contains("엽산") || lower.contains("folate") || lower.contains("folic") || compact.contains("b9")) ids.add(NutrientId.FOLATE)
        if (compact.contains("비타민c") || lower.contains("vitamin c") || compact.contains("vitaminc") || compact.contains("루틴")) ids.add(NutrientId.VITAMIN_C)
        if (compact.contains("비타민d") || lower.contains("vitamin d") || compact.contains("vitamind")) ids.add(NutrientId.VITAMIN_D)
        if (compact.contains("비타민e") || lower.contains("vitamin e") || compact.contains("vitamine")) ids.add(NutrientId.VITAMIN_E)
        if (compact.contains("오메가") || lower.contains("omega") || compact.contains("지방산")) ids.add(NutrientId.OMEGA_3)
        if (compact.contains("칼륨") || lower.contains("potassium")) ids.add(NutrientId.POTASSIUM)
        if (compact.contains("프로바이오틱스") || lower.contains("probiotic")) ids.add(NutrientId.PROBIOTICS)
        if (compact.contains("루테인") || compact.contains("지아잔틴") || lower.contains("lutein")) ids.add(NutrientId.LUTEIN)
        if (compact.contains("항산화") || lower.contains("antioxidant")) ids.add(NutrientId.ANTIOXIDANTS)
        if (compact.contains("셀레늄") || lower.contains("selenium")) ids.add(NutrientId.SELENIUM)
        if (compact.contains("수분") || lower.contains("hydration")) ids.add(NutrientId.HYDRATION)
        if (compact.contains("종합비타민") || lower.contains("multivitamin")) ids.add(NutrientId.MULTIVITAMIN)

        return ids
    }

    fun matchesNutrient(rawName: String, target: NutrientId): Boolean {
        val ids = canonicalNutrientIds(rawName)
        if (target in ids) return true
        if (target == NutrientId.VITAMIN_B) {
            return ids.any {
                it in setOf(
                    NutrientId.VITAMIN_B1,
                    NutrientId.VITAMIN_B2,
                    NutrientId.VITAMIN_B6,
                    NutrientId.VITAMIN_B12,
                    NutrientId.BIOTIN
                )
            }
        }
        return false
    }

    fun matchesNutrientText(rawName: String, target: String): Boolean {
        val targetId = when (target.replace(" ", "").lowercase(Locale.ROOT)) {
            "철분", "iron" -> NutrientId.IRON
            "아연", "zinc" -> NutrientId.ZINC
            "비오틴", "biotin" -> NutrientId.BIOTIN
            "칼슘", "calcium" -> NutrientId.CALCIUM
            "마그네슘", "magnesium" -> NutrientId.MAGNESIUM
            "비타민d", "vitamind" -> NutrientId.VITAMIN_D
            "비타민b", "비타민b군", "vitaminb" -> NutrientId.VITAMIN_B
            else -> null
        }
        return if (targetId != null) {
            matchesNutrient(rawName, targetId)
        } else {
            rawName.replace(" ", "").contains(target.replace(" ", ""), ignoreCase = true)
        }
    }

    fun primaryKey(rawName: String): String {
        val ids = canonicalNutrientIds(rawName)
        return if (ids.isNotEmpty()) ids.joinToString("+") { it.name } else rawName.trim().lowercase(Locale.ROOT)
    }

    fun canonicalDisplayName(id: NutrientId): String = when (id) {
        NutrientId.IRON -> "철분 (Iron)"
        NutrientId.ZINC -> "아연 (Zinc)"
        NutrientId.BIOTIN -> "비오틴 (Biotin)"
        NutrientId.CALCIUM -> "칼슘 (Calcium)"
        NutrientId.MAGNESIUM -> "마그네슘 (Magnesium)"
        NutrientId.PROTEIN -> "단백질 (Protein)"
        NutrientId.VITAMIN_A -> "비타민 A"
        NutrientId.VITAMIN_B -> "비타민 B군"
        NutrientId.VITAMIN_B1 -> "비타민 B1 (티아민)"
        NutrientId.VITAMIN_B2 -> "비타민 B2 (리보플라빈)"
        NutrientId.VITAMIN_B6 -> "비타민 B6"
        NutrientId.VITAMIN_B12 -> "비타민 B12"
        NutrientId.VITAMIN_C -> "비타민 C"
        NutrientId.VITAMIN_D -> "비타민 D"
        NutrientId.VITAMIN_E -> "비타민 E"
        NutrientId.FOLATE -> "엽산 (Folate)"
        NutrientId.OMEGA_3 -> "오메가-3 지방산"
        NutrientId.POTASSIUM -> "칼륨 (Potassium)"
        NutrientId.PROBIOTICS -> "프로바이오틱스"
        NutrientId.LUTEIN -> "루테인/지아잔틴"
        NutrientId.ANTIOXIDANTS -> "항산화 영양소"
        NutrientId.SELENIUM -> "셀레늄"
        NutrientId.HYDRATION -> "수분"
        NutrientId.MULTIVITAMIN -> "종합 비타민"
    }
}
