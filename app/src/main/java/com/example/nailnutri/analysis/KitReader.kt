package com.example.nailnutri.analysis

import android.graphics.Bitmap
import android.graphics.Color
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.Locale
import java.util.UUID
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Optional 4-Parameter Logistic (4PL) calibration curve for lot-specific quantitative LFA strips.
 */
data class KitCalibrationCurve(
    val topAsymptote: Double,
    val bottomAsymptote: Double,
    val ec50: Double,
    val hillSlope: Double,
    val isCompetitive: Boolean = false
) {
    fun ratioToConcentration(ratio: Double): Double {
        val r = ratio.coerceIn(0.0, 2.0)
        // Standard linear fallback unless caller supplies a calibrated EC50 curve
        if (ec50 <= 0.0 || hillSlope == 0.0 || topAsymptote == bottomAsymptote) {
            return (r * 45.0).coerceIn(4.0, 92.0)
        }
        val num = topAsymptote - bottomAsymptote
        val denom = (r - bottomAsymptote).coerceAtLeast(1e-4)
        val term = (num / denom) - 1.0
        if (term <= 0.0) return if (isCompetitive) 4.0 else 92.0
        val conc = ec50 * term.pow(1.0 / hillSlope)
        return conc.coerceIn(4.0, 92.0)
    }
}

object KitReader {

    // Shared guide box ratios matching LfaScanScreen blue dashed frame
    const val GUIDE_WIDTH_RATIO = 0.80f
    const val GUIDE_HEIGHT_RATIO = 0.12f

    fun cropGuideRegion(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 10 || h <= 10) return bitmap
        // Slight padding around the drawn box so tilted strips stay inside
        val cropW = (w * (GUIDE_WIDTH_RATIO + 0.08f).coerceAtMost(1.0f)).toInt().coerceIn(1, w)
        val cropH = (h * (GUIDE_HEIGHT_RATIO + 0.16f).coerceAtMost(1.0f)).toInt().coerceIn(1, h)
        val x = ((w - cropW) / 2).coerceIn(0, w - cropW)
        val y = ((h - cropH) / 2).coerceIn(0, h - cropH)
        return Bitmap.createBitmap(bitmap, x, y, cropW, cropH)
    }

    /**
     * Weighted intensity favoring Green channel absorbance (maximizes colloidal gold red/pink line
     * contrast while remaining identical to grayscale intensity for neutral monochrome test lines).
     */
    private fun goldContrastIntensity(pixel: Int): Double {
        return 0.20 * Color.red(pixel) + 0.60 * Color.green(pixel) + 0.20 * Color.blue(pixel)
    }

    fun readKit(
        bitmap: Bitmap,
        imagePath: String,
        calibrationCurve: KitCalibrationCurve? = null
    ): NailAnalysisResult {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 10 || height <= 10) {
            return buildNotDetectedResult(imagePath, "유효한 진단 키트 이미지가 아닙니다. 다시 촬영해 주세요.")
        }

        // B3: Multi-band scan across height * 0.35..0.65 averaging a 5-row vertical strip per band
        // to suppress single-pixel dust/noise while handling tilted or slightly misaligned kits.
        val startX = (width * 0.25).toInt().coerceIn(0, width - 1)
        val endX = (width * 0.85).toInt().coerceIn(startX, width - 1)
        val length = endX - startX + 1
        val scanRatios = doubleArrayOf(0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65)
        val halfBand = (height / 60).coerceIn(0, 3)

        var bestProfile: DoubleArray? = null
        var bestStdDev = -1.0
        val rowBuffer = IntArray(width)

        for (ratio in scanRatios) {
            val centerY = (height * ratio).toInt().coerceIn(0, height - 1)
            val yMin = (centerY - halfBand).coerceAtLeast(0)
            val yMax = (centerY + halfBand).coerceAtMost(height - 1)
            val bandRows = yMax - yMin + 1
            val profile = DoubleArray(width)

            for (y in yMin..yMax) {
                bitmap.getPixels(rowBuffer, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    profile[x] += goldContrastIntensity(rowBuffer[x])
                }
            }
            for (x in 0 until width) profile[x] /= bandRows

            var sum = 0.0
            for (i in 0 until length) sum += profile[startX + i]
            val mean = sum / length
            var sumSqDiff = 0.0
            for (i in 0 until length) {
                val diff = profile[startX + i] - mean
                sumSqDiff += diff * diff
            }
            val stdDev = sqrt(sumSqDiff / length)
            if (stdDev > bestStdDev) {
                bestStdDev = stdDev
                bestProfile = profile
            }
        }

        val intensities = bestProfile
        if (intensities == null || bestStdDev < 8.0) {
            return buildNotDetectedResult(imagePath, "진단 키트를 감지하지 못했습니다. 키트 위치를 확인해 주세요.")
        }

        // Robust strip background: 85th percentile inside strip window (avoids specular glare max spikes)
        val stripValues = intensities.sliceArray(startX..endX).apply { sort() }
        val bgValue = stripValues[(stripValues.size * 0.85).toInt().coerceAtMost(stripValues.lastIndex)]

        // Search actual local minima without hardcoded 180.0 ceiling/floor
        val cStart = (width * 0.30).toInt().coerceIn(0, width - 1)
        val cEnd = (width * 0.50).toInt().coerceIn(cStart, width - 1)
        val tStart = (width * 0.51).toInt().coerceIn(0, width - 1)
        val tEnd = (width * 0.80).toInt().coerceIn(tStart, width - 1)

        var cVal = Double.MAX_VALUE
        var cIdx = cStart
        for (i in cStart..cEnd) {
            if (intensities[i] < cVal) {
                cVal = intensities[i]
                cIdx = i
            }
        }
        var tVal = Double.MAX_VALUE
        for (i in tStart..tEnd) {
            if (intensities[i] < tVal) tVal = intensities[i]
        }

        val cDip = (bgValue - cVal).coerceAtLeast(0.0)
        val tDip = (bgValue - tVal).coerceAtLeast(0.0)

        // Require at least 2 contiguous darkened columns near C-peak to reject 1px dust/glare speckles
        val cHalfThresh = bgValue - cDip * 0.5
        val cSupportCols = (maxOf(cStart, cIdx - 3)..minOf(cEnd, cIdx + 3)).count { intensities[it] <= cHalfThresh }

        // Control (C) line MUST be clearly present for a valid LFA reading
        val minValidControlDip = maxOf(18.0, bgValue * 0.12)
        if (cDip < minValidControlDip || cSupportCols < 2) {
            return NailAnalysisResult(
                id = UUID.randomUUID().toString(),
                date = DateUtils.nowFormatted(),
                imagePath = imagePath,
                symptoms = listOf("유효하지 않은 키트 (대조선 C 미감지)"),
                deficientNutrients = emptyList(),
                sufficientNutrients = emptyList(),
                overallAdvice = "대조선(C 라인)이 명확하게 확인되지 않아 판독이 불가능합니다. 키트 방향(좌측 C / 우측 T)과 조명을 확인하고 다시 촬영해 주세요."
            )
        }

        val colorRatio = (tDip / cDip).coerceIn(0.0, 2.5)
        val vitDLevel = calibrationCurve?.ratioToConcentration(colorRatio)
            ?: (colorRatio * 45.0).coerceIn(4.0, 92.0)
        val isDeficient = vitDLevel < 30.0
        val calibrationNote = if (calibrationCurve == null) {
            " (※ 제조사 로트별 정량 보정곡선 미적용 참고 추정치)"
        } else {
            ""
        }

        val dateStr = DateUtils.nowFormatted()
        val mockId = UUID.randomUUID().toString()

        return if (isDeficient) {
            NailAnalysisResult(
                id = mockId,
                date = dateStr,
                imagePath = imagePath,
                symptoms = listOf("비타민 D 결핍 수치 감지 (${String.format(Locale.US, "%.1f", vitDLevel)} ng/mL)"),
                deficientNutrients = listOf(
                    NutrientDetail(
                        "비타민 D", "Moderate",
                        "시약 스트립 발색 비율(T/C: ${String.format(Locale.US, "%.2f", colorRatio)}) 판독 결과 비타민 D 추정 농도가 ${String.format(Locale.US, "%.1f", vitDLevel)} ng/mL로 기준치(30.0 ng/mL) 미만입니다.$calibrationNote",
                        listOf("등푸른 생선", "표고버섯", "달걀노른자", "연어")
                    ),
                    NutrientDetail(
                        "칼슘", "Moderate",
                        "비타민 D는 장내 칼슘 흡수율을 제어하는 핵심 영양소로 장기 결핍 시 골조직에 영향을 줍니다.",
                        listOf("우유", "치즈", "멸치", "두부")
                    )
                ),
                sufficientNutrients = emptyList(),
                overallAdvice = "자가 진단 시약 LFA 리더기 판정 결과 비타민 D가 ${String.format(Locale.US, "%.1f", vitDLevel)} ng/mL로 결핍 의심 수준입니다. 정확한 수치는 혈액검사로 확인하고, 햇빛 노출·연어·달걀노른자 섭취를 권장합니다.$calibrationNote"
            )
        } else {
            buildDefaultResult(imagePath, vitDLevel, colorRatio, calibrationNote)
        }
    }

    private fun buildNotDetectedResult(imagePath: String, message: String): NailAnalysisResult {
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = imagePath,
            symptoms = listOf("키트 미감지"),
            deficientNutrients = emptyList(),
            sufficientNutrients = emptyList(),
            overallAdvice = message
        )
    }

    private fun buildDefaultResult(
        imagePath: String,
        level: Double,
        ratio: Double,
        calibrationNote: String
    ): NailAnalysisResult {
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = imagePath,
            symptoms = listOf("비타민 D 농도 양호 (${String.format(Locale.US, "%.1f", level)} ng/mL)"),
            deficientNutrients = emptyList(),
            sufficientNutrients = listOf(
                SufficientNutrientDetail(
                    "비타민 D",
                    "화학 시약선 발색 비율(T/C: ${String.format(Locale.US, "%.2f", ratio)}) 추정치가 ${String.format(Locale.US, "%.1f", level)} ng/mL로 정상 범주에 부합합니다.$calibrationNote",
                    "면역력 유지 및 골세포 형성 촉진"
                )
            ),
            overallAdvice = "LFA 스트립 스캔 판독 결과 비타민 D 추정 지수가 ${String.format(Locale.US, "%.1f", level)} ng/mL로 양호한 범위입니다.$calibrationNote"
        )
    }
}
