package com.example.nailnutri.analysis

import android.graphics.Bitmap
import android.graphics.Color
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

object ConjunctivaAnalyzer {

    // Shared guide ROI aligned with AnemiaScanScreen dashed red box
    const val ROI_X_MIN = 0.15f
    const val ROI_X_MAX = 0.85f
    const val ROI_Y_MIN = 0.55f
    const val ROI_Y_MAX = 0.72f

    fun analyze(bitmap: Bitmap, imagePath: String): NailAnalysisResult {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return buildRetryResult(imagePath, "유효하지 않은 이미지입니다. 다시 촬영해 주세요.")

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        // 1. Luminance check (reject too dark / over-exposed)
        var totalLuma = 0.0; var lumaCount = 0
        for (y in 0 until height step 4) {
            for (x in 0 until width step 4) {
                val px = pixels[y * width + x]
                totalLuma += 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                lumaCount++
            }
        }
        val avgLuma = if (lumaCount > 0) totalLuma / lumaCount else 0.0
        if (avgLuma < 40.0 || avgLuma > 220.0) {
            return NailAnalysisResult(
                id = UUID.randomUUID().toString(),
                date = DateUtils.nowFormatted(),
                imagePath = imagePath,
                symptoms = listOf("조도 부적합"),
                deficientNutrients = emptyList(),
                sufficientNutrients = emptyList(),
                overallAdvice = "촬영 환경의 조도가 너무 어둡거나 밝습니다. 적절한 조도에서 다시 촬영해 주세요."
            )
        }

        // 2. White Balance via Sclera — neutral low-saturation bright pixels with clamped gains
        var scleraR = 0.0; var scleraG = 0.0; var scleraB = 0.0; var scleraCount = 0
        val sclYMin = (height * 0.15).toInt()
        val sclYMax = (height * 0.52).toInt().coerceAtMost(height - 1)
        val sclXMin = (width * 0.15).toInt()
        val sclXMax = (width * 0.85).toInt().coerceAtMost(width - 1)
        for (y in sclYMin..sclYMax) {
            for (x in sclXMin..sclXMax) {
                val px = pixels[y * width + x]
                val r = Color.red(px); val g = Color.green(px); val b = Color.blue(px)
                val maxC = maxOf(r, g, b); val minC = minOf(r, g, b)
                val s = if (maxC > 0) (maxC - minC).toFloat() / maxC else 0f
                val v = maxC / 255f
                // Exclude clipped white glare (> 0.96), jaundiced yellow, and hyperemic red pixels
                if (s < 0.10f && v in 0.72f..0.96f && abs(r - g) < 18 && abs(g - b) < 18) {
                    scleraR += r; scleraG += g; scleraB += b; scleraCount++
                }
            }
        }

        val scaleR: Double
        val scaleG: Double
        val scaleB: Double
        if (scleraCount > 50) {
            val meanR = scleraR / scleraCount
            val meanG = scleraG / scleraCount
            val meanB = scleraB / scleraCount
            val targetWhite = ((meanR + meanG + meanB) / 3.0).coerceIn(180.0, 240.0)
            // Clamped gains prevent clipping bright channels and amplifying sensor noise
            scaleR = (targetWhite / meanR).coerceIn(0.75, 1.35)
            scaleG = (targetWhite / meanG).coerceIn(0.75, 1.35)
            scaleB = (targetWhite / meanB).coerceIn(0.75, 1.35)
        } else {
            scaleR = 1.0; scaleG = 1.0; scaleB = 1.0
        }

        // 3. Conjunctiva Region Scan aligned with AnemiaScanScreen guide box
        val roiYMin = (height * ROI_Y_MIN).toInt().coerceIn(0, height - 1)
        val roiYMax = (height * ROI_Y_MAX).toInt().coerceIn(roiYMin, height - 1)
        val roiXMin = (width * ROI_X_MIN).toInt().coerceIn(0, width - 1)
        val roiXMax = (width * ROI_X_MAX).toInt().coerceIn(roiXMin, width - 1)

        var totalRI = 0.0
        var totalNRI = 0.0
        var totalLabA = 0.0
        var conjCount = 0
        var glareCount = 0
        val riValues = mutableListOf<Double>()

        for (y in roiYMin..roiYMax) {
            for (x in roiXMin..roiXMax) {
                val px = pixels[y * width + x]
                val r = (Color.red(px) * scaleR).coerceIn(0.0, 255.0)
                val g = (Color.green(px) * scaleG).coerceIn(0.0, 255.0)
                val b = (Color.blue(px) * scaleB).coerceIn(0.0, 255.0)

                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val v = maxC / 255.0
                val delta = maxC - minC
                val s = if (maxC > 0.0) delta / maxC else 0.0

                // Mask eyelashes/shadows (v < 0.22) and specular tear glare (v > 0.92)
                if (v > 0.92) {
                    glareCount++
                    continue
                }
                if (v < 0.22) continue

                var h = 0.0
                if (delta > 0.0) {
                    h = when (maxC) {
                        r -> ((g - b) / delta + 6.0) % 6.0
                        g -> (b - r) / delta + 2.0
                        else -> (r - g) / delta + 4.0
                    } * 60.0
                }
                // Keep mucosal red/pink/pale tissue; filter blue/green background or dark yellow noise
                val isTissueLike = (h <= 45.0 || h >= 315.0) || s < 0.18
                if (!isTissueLike) continue

                val sumRGB = r + g + b + 1.0
                val ri = (r - b) / sumRGB
                val nri = r / sumRGB
                val (_, labA, _) = NailFeatureExtractor.rgbToLab(r.toInt(), g.toInt(), b.toInt())

                totalRI += ri
                totalNRI += nri
                totalLabA += labA
                riValues.add(ri)
                conjCount++
            }
        }

        val roiPixels = ((roiYMax - roiYMin + 1) * (roiXMax - roiXMin + 1)).coerceAtLeast(1)
        val glareFraction = glareCount.toDouble() / roiPixels
        // Never return fake "healthy" when too few valid tissue pixels were detected or glare washed out ROI
        if (conjCount < 50 || glareFraction > 0.45) {
            return buildRetryResult(
                imagePath,
                if (glareFraction > 0.45) {
                    "결막 부위에 빛 반사가 너무 강합니다. 각도를 조절하여 다시 촬영해 주세요."
                } else {
                    "유효한 결막 영역이 충분히 감지되지 않았습니다. 아래 눈꺼풀을 부드럽게 당겨 빨간 가이드 박스 안에 맞춰 다시 촬영해 주세요."
                }
            )
        }

        val wbFactor = if (scleraCount > 50) 1.0 else 0.78
        val coverageFactor = (conjCount.toDouble() / (roiPixels * 0.25)).coerceIn(0.4, 1.0)
        val qualityConfidence = (wbFactor * coverageFactor * (1.0 - glareFraction * 0.5)).toFloat().coerceIn(0.25f, 0.95f)

        val avgRI = totalRI / conjCount
        val avgNRI = totalNRI / conjCount
        val avgLabA = totalLabA / conjCount

        var riVarianceAcc = 0.0
        for (ri in riValues) {
            val d = ri - avgRI
            riVarianceAcc += d * d
        }
        val riStdDev = sqrt(riVarianceAcc / riValues.size)

        // Combine illumination-invariant RI with perceptual CIE a* redness
        val isAnemic = avgRI < 0.04 || avgLabA < 6.0
        val isPallor = (avgRI < 0.065 && avgNRI < 0.38) || avgLabA < 10.0
        val hasNonUniformRedness = riStdDev > 0.06

        val dateStr = DateUtils.nowFormatted()
        val mockId = UUID.randomUUID().toString()

        return when {
            isAnemic || isPallor -> {
                val severity = if (isAnemic) "Severe" else "Moderate"
                val riFormatted = String.format(Locale.US, "%.3f", avgRI)
                val aFormatted = String.format(Locale.US, "%.1f", avgLabA)
                NailAnalysisResult(
                    id = mockId,
                    date = dateStr,
                    imagePath = imagePath,
                    symptoms = buildList {
                        add("안구 결막 창백 (헤모글로빈 부족 의심, RI: $riFormatted, a*: $aFormatted)")
                        if (hasNonUniformRedness) add("결막 혈색 불균일 (국소 창백 또는 출혈반 의심)")
                    },
                    deficientNutrients = listOf(
                        NutrientDetail(
                            "철분", severity,
                            "결막 혈관의 적혈구 헤모글로빈 색상 지수(RI: $riFormatted, a*: $aFormatted)가 정상 기준치를 하회하여 철결핍성 빈혈 위험이 감지되었습니다.",
                            listOf("붉은 살코기", "시금치", "조개류", "건포도")
                        ),
                        NutrientDetail(
                            "비타민 B12", "Moderate",
                            "적혈구 성숙과 신경 기능에 필수적인 비타민 B12 결핍이 창백한 결막과 동반되는 경우가 많습니다.",
                            listOf("조개류", "연어", "육류", "우유")
                        )
                    ),
                    sufficientNutrients = listOf(
                        SufficientNutrientDetail("비타민 C", "철분 흡수를 촉진시키는 항산화 인자를 함께 섭취하면 도움이 됩니다.", "철분 생체 흡수율 향상")
                    ),
                    overallAdvice = "눈꺼풀 안쪽 결막 부위의 혈색 지수(RI: $riFormatted, a*: $aFormatted)가 창백하게 측정되었습니다. 조명 영향 가능성이 있으므로 자연광에서 재확인하시고, 증상 지속 시 혈액검사(헤모글로빈/페리틴)를 권장합니다.",
                    confidence = qualityConfidence
                )
            }
            hasNonUniformRedness -> {
                NailAnalysisResult(
                    id = mockId,
                    date = dateStr,
                    imagePath = imagePath,
                    symptoms = listOf("결막 혈색 불균일 (미세 혈관 불안정 의심)"),
                    deficientNutrients = listOf(
                        NutrientDetail(
                            "비타민 C & 루틴", "Moderate",
                            "결막 미세혈관의 혈색 분포가 불균일하며, 모세혈관 탄력 관리가 권장됩니다.",
                            listOf("키위", "파프리카", "메밀", "감귤류")
                        )
                    ),
                    sufficientNutrients = listOf(
                        SufficientNutrientDetail("철분", "전반적인 결막 혈색은 유지되고 있어 중증 빈혈 가능성은 낮습니다.", "헤모글로빈 산소 공급")
                    ),
                    overallAdvice = "결막의 전반적인 혈색은 양호하나 국소적 혈색 불균일이 감지되었습니다. 비타민 C와 루틴 섭취를 늘리고 눈의 피로를 줄여주세요.",
                    confidence = qualityConfidence
                )
            }
            else -> buildHealthyResult(imagePath, qualityConfidence)
        }
    }

    private fun buildRetryResult(imagePath: String, message: String): NailAnalysisResult {
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = imagePath,
            symptoms = listOf("결막 미감지"),
            deficientNutrients = emptyList(),
            sufficientNutrients = emptyList(),
            overallAdvice = message,
            confidence = 0f
        )
    }

    private fun buildHealthyResult(imagePath: String, confidence: Float): NailAnalysisResult {
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = imagePath,
            symptoms = listOf("특이사항 없음 (결막 상태 양호)"),
            deficientNutrients = emptyList(),
            sufficientNutrients = listOf(
                SufficientNutrientDetail(
                    "철분",
                    "결막 혈색 지수(Redness Index)가 정상 범위에 있어 헤모글로빈 수치가 양호합니다.",
                    "산소 운반 및 헤모글로빈 형성"
                )
            ),
            overallAdvice = "안구 결막 촬영 분석 결과, 헤모글로빈 색상 지수가 균일하고 정상 범위 내에 있습니다. 현재의 균형 잡힌 식단을 유지하세요.",
            confidence = confidence
        )
    }
}
