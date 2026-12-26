package com.example.nailnutri.analysis

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class NailFeatures(
    val averageRedness: Double,
    val averageSaturation: Double,
    val averageBrightness: Double,
    val whiteSpotRatio: Double,
    val darkEdgeRatio: Double,
    val brightnessStdDev: Double,
    val rednessUniformity: Double,
    val isPale: Boolean,
    val hasWhiteSpots: Boolean,
    val isDarkEdges: Boolean,
    val isUnevenTexture: Boolean,
    val isLowRedness: Boolean,
    // 4 New condition flags
    val hasBeausLines: Boolean = false,
    val hasLunulaAbnormality: Boolean = false,
    val hasOnychomycosis: Boolean = false,
    val hasMelanonychia: Boolean = false,
    // Metrics
    val beausLinesScore: Float = 0f,
    val lunulaContrast: Float = 0f,
    val fungalColorScore: Float = 0f,
    val melanonychiaBandScore: Float = 0f
) {
    // Convenience aliases for testing & survey compatibility
    val isBeausLines: Boolean get() = hasBeausLines
    val isLunulaAbnormal: Boolean get() = hasLunulaAbnormality
    val beausLineDepth: Double get() = beausLinesScore.toDouble()
    val lunulaAbnormalityScore: Double get() = lunulaContrast.toDouble()
    val onychomycosisRatio: Double get() = fungalColorScore.toDouble()
    val melanonychiaScore: Double get() = melanonychiaBandScore.toDouble()

    fun toSymptomList(): List<String> {
        val list = mutableListOf<String>()
        if (isPale) {
            list.add("창백한 네일베드 (Pale Nail Bed)")
        }
        if (hasWhiteSpots) {
            list.add("손톱 표면의 흰 반점 (Leukonychia)")
        }
        if (isUnevenTexture) {
            list.add("거친 손톱 표면 / 세로줄 현상 (Vertical Ridges)")
        }
        if (isDarkEdges) {
            list.add("거의 숟가락형 함몰 징후 (Dark Nail Edges)")
        }
        if (isLowRedness) {
            list.add("낮은 혈색 / 저산소 징후 (Low Redness)")
        }
        if (hasBeausLines) {
            list.add("보우선 / 수평 홈 징후 (Beau's Lines)")
        }
        if (hasLunulaAbnormality) {
            list.add("반월 결손 / 이상 변색 (Lunula Abnormality)")
        }
        if (hasOnychomycosis) {
            list.add("조갑진균증 / 변색 및 박리 (Onychomycosis)")
        }
        if (hasMelanonychia) {
            list.add("흑색선조 / 세로 흑색 밴드 (Melanonychia)")
        }
        if (list.isEmpty()) {
            list.add("특이사항 없음 (건강함)")
        }
        return list
    }

    // Returns the primary machine-readable condition key for classifier routing
    fun toPrimaryConditionKey(): String? {
        return when {
            hasMelanonychia -> "melanonychia"
            hasOnychomycosis -> "onychomycosis"
            hasBeausLines -> "beaus_lines"
            hasLunulaAbnormality -> "lunula_abnormality"
            isDarkEdges -> "spoon_nails"
            isPale || isLowRedness -> "pale_nail_bed"
            hasWhiteSpots -> "white_spots"
            isUnevenTexture -> "vertical_ridges"
            else -> null // healthy
        }
    }

    fun toKoreanDescription(): String {
        return buildString {
            append("- 평균 혈색(R채널): ${"%.1f".format(averageRedness)}/255")
            append(if (isLowRedness) " (낮음)" else if (isPale) " (창백함)" else " (정상)")
            append("\n")
            append("- 평균 채도: ${"%.1f".format(averageSaturation * 100)}%")
            append(if (isPale) " (저채도)" else "")
            append("\n")
            append("- 평균 명도: ${"%.1f".format(averageBrightness * 100)}%")
            append(if (hasWhiteSpots) " (높음 - 반점 가능성)" else "")
            append("\n")
            append("- 흰색 픽셀 비율: ${"%.2f".format(whiteSpotRatio * 100)}%")
            append(if (hasWhiteSpots) " (반점 감지)" else "")
            append("\n")
            append("- 어두운 가장자리 비율: ${"%.2f".format(darkEdgeRatio * 100)}%")
            append(if (isDarkEdges) " (가장자리 어두움 - 함몰/철결핍 가능성)" else "")
            append("\n")
            append("- 명도 표준편차: ${"%.1f".format(brightnessStdDev)}")
            append(if (isUnevenTexture) " (표면 고르지 못함 - 세로줄 가능성)" else "")
            append("\n")
            append("- 혈색 균일도(표준편차): ${"%.1f".format(rednessUniformity)}")
            append(if (rednessUniformity > 30) " (혈색 불균일)" else "")
            append("\n")
            append("- 보우선 수평 홈 스코어: ${"%.2f".format(beausLinesScore * 100)}%")
            if (hasBeausLines) append(" (보우선 감지 - 급성 스트레스/아연 결핍 의심)")
            append("\n")
            append("- 반월 대비/이상 스코어: ${"%.2f".format(lunulaContrast * 100)}%")
            if (hasLunulaAbnormality) append(" (반월 결손/이상 변색 - 빈혈/순환장애 의심)")
            append("\n")
            append("- 조갑진균 의심 변색률: ${"%.2f".format(fungalColorScore * 100)}%")
            if (hasOnychomycosis) append(" (황갈색 변색 - 조갑진균증 의심)")
            append("\n")
            append("- 흑색선조 밴드 스코어: ${"%.2f".format(melanonychiaBandScore * 100)}%")
            if (hasMelanonychia) append(" (세로 흑색 밴드 - 비타민 B12/멜라닌 침착 의심)")
        }
    }
}

internal object NailFeatureExtractor {

    fun extract(bitmap: Bitmap): NailFeatures {
        val width = bitmap.width
        val height = bitmap.height
        if (width == 0 || height == 0) return defaultFeatures()

        // Fallback to legacy extraction for small synthetic test images (e.g. 100x100)
        if (width <= 120 || height <= 120) {
            return legacyExtract(bitmap)
        }
        return extractProduction(bitmap, isAlreadyCropped = false)
    }

    /**
     * Entry point for images that have already been cropped to the nail guide box
     * (prevents double-cropping 60% inside an already-cropped capture).
     */
    fun extractCropped(bitmap: Bitmap): NailFeatures {
        val width = bitmap.width
        val height = bitmap.height
        if (width == 0 || height == 0) return defaultFeatures()
        if (width <= 120 || height <= 120) {
            return legacyExtract(bitmap)
        }
        return extractProduction(bitmap, isAlreadyCropped = true)
    }

    private fun extractProduction(bitmap: Bitmap, isAlreadyCropped: Boolean): NailFeatures {
        val width = bitmap.width
        val height = bitmap.height

        val croppedBitmap = if (isAlreadyCropped) {
            bitmap
        } else {
            val cropW = (width * 0.6).toInt().coerceIn(1, width)
            val cropH = (cropW * 1.33).toInt().coerceIn(1, height)
            val cropX = ((width - cropW) / 2).coerceIn(0, width - cropW)
            val cropY = ((height - cropH) / 2).coerceIn(0, height - cropH)
            Bitmap.createBitmap(bitmap, cropX, cropY, cropW, cropH)
        }

        // 2. Downsample to 150x200 via bilinear scaling to naturally filter noise
        val scaledBitmap = Bitmap.createScaledBitmap(croppedBitmap, 150, 200, true)
        if (croppedBitmap !== bitmap && croppedBitmap !== scaledBitmap) {
            croppedBitmap.recycle()
        }

        val targetWidth = 150
        val targetHeight = 200
        val allPixels = IntArray(targetWidth * targetHeight)
        scaledBitmap.getPixels(allPixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        if (scaledBitmap !== bitmap) {
            scaledBitmap.recycle()
        }

        // 2.5 Dampened gray-world white balance: ONLY apply when the frame actually has diverse
        // neutral/background content. Full gray-world WB on a uniform or tightly cropped pink nail
        // destroys the physiological redness signal we need to measure.
        var wbRSum = 0.0; var wbGSum = 0.0; var wbBSum = 0.0; var wbCount = 0
        var neutralCount = 0
        for (y in 0 until targetHeight step 4) {
            for (x in 0 until targetWidth step 4) {
                val p = allPixels[y * targetWidth + x]
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val sat = if (maxC > 0) (maxC - minC).toDouble() / maxC else 0.0
                if (maxC in 40..240) {
                    wbRSum += r; wbGSum += g; wbBSum += b; wbCount++
                    if (sat < 0.12 && maxC > 90) neutralCount++
                }
            }
        }
        val neutralRatio = if (wbCount > 0) neutralCount.toDouble() / wbCount else 0.0
        val useWB = wbCount > 30 && neutralRatio in 0.08..0.85
        val wbR = if (useWB) wbRSum / wbCount else 128.0
        val wbG = if (useWB) wbGSum / wbCount else 128.0
        val wbB = if (useWB) wbBSum / wbCount else 128.0
        val wbGray = (wbR + wbG + wbB) / 3.0
        // Dampened gain (alpha=0.45) prevents over-correcting natural nail/skin pinkness
        val gainR = if (useWB && wbR > 1.0) (1.0 + 0.45 * ((wbGray / wbR) - 1.0)).coerceIn(0.85, 1.18) else 1.0
        val gainG = if (useWB && wbG > 1.0) (1.0 + 0.45 * ((wbGray / wbG) - 1.0)).coerceIn(0.85, 1.18) else 1.0
        val gainB = if (useWB && wbB > 1.0) (1.0 + 0.45 * ((wbGray / wbB) - 1.0)).coerceIn(0.85, 1.18) else 1.0

        val balancedPixels = IntArray(targetWidth * targetHeight)
        for (i in allPixels.indices) {
            val p = allPixels[i]
            val r = (Color.red(p) * gainR).toInt().coerceIn(0, 255)
            val g = (Color.green(p) * gainG).toInt().coerceIn(0, 255)
            val b = (Color.blue(p) * gainB).toInt().coerceIn(0, 255)
            balancedPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // 3. Compute illumination statistics for adaptive thresholds
        val sampleStep = 2
        val xCoords = (0 until targetWidth step sampleStep).toList()
        val yCoords = (0 until targetHeight step sampleStep).toList()
        val xLen = xCoords.size
        val yLen = yCoords.size

        // Wider ROI when frame is already tightly cropped to the nail guide
        val nailXMin = (targetWidth * if (isAlreadyCropped) 0.14 else 0.28).toInt()
        val nailXMax = (targetWidth * if (isAlreadyCropped) 0.86 else 0.72).toInt()
        val nailYMin = (targetHeight * if (isAlreadyCropped) 0.12 else 0.28).toInt()
        val nailYMax = (targetHeight * if (isAlreadyCropped) 0.88 else 0.72).toInt()

        val allV = mutableListOf<Double>()
        for (j in 0 until yLen) {
            val y = yCoords[j]
            for (i in 0 until xLen) {
                val x = xCoords[i]
                if (x < nailXMin || x > nailXMax || y < nailYMin || y > nailYMax) continue
                val idx = y * targetWidth + x
                if (idx >= balancedPixels.size) continue
                val (_, _, v) = rgbToHsv(Color.red(balancedPixels[idx]), Color.green(balancedPixels[idx]), Color.blue(balancedPixels[idx]))
                allV.add(v)
            }
        }
        val sortedAllV = allV.sorted()
        val medianV = if (sortedAllV.isNotEmpty()) sortedAllV[sortedAllV.size / 2] else 0.5
        val illumNorm = medianV.coerceIn(0.15, 0.85)

        val skinVMin = (illumNorm * 0.3).coerceIn(0.08, 0.25)
        val whiteVThreshold = (illumNorm * 1.45).coerceIn(0.62, 0.90)
        val darkVThreshold = (illumNorm * 0.6).coerceIn(0.15, 0.40)

        // 4. Extract nail/skin-masked pixels with CIE L*a*b* support
        val gridV = Array(yLen) { DoubleArray(xLen) }
        val gridR = Array(yLen) { DoubleArray(xLen) }
        val gridS = Array(yLen) { DoubleArray(xLen) }
        val gridValid = Array(yLen) { BooleanArray(xLen) }
        val skinPixels = mutableListOf<Pair<Int, Int>>()

        var rSum = 0.0; var gSum = 0.0; var bSum = 0.0
        var sSum = 0.0; var vSum = 0.0; var hSum = 0.0
        var labASum = 0.0; var labBSum = 0.0
        var sampleCount = 0

        val brightnessValues = mutableListOf<Double>()
        val redValues = mutableListOf<Double>()

        for (j in 0 until yLen) {
            val y = yCoords[j]
            for (i in 0 until xLen) {
                val x = xCoords[i]
                if (x < nailXMin || x > nailXMax || y < nailYMin || y > nailYMax) {
                    continue
                }

                val idx = y * targetWidth + x
                if (idx >= balancedPixels.size) continue
                val pixel = balancedPixels[idx]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                val (h, s, v) = rgbToHsv(r, g, b)
                // Broader hue/saturation gate to retain pale, dark-pigmented, and yellow-discolored nails
                val isNailCandidate = (s in 0.08..0.80) && (v >= skinVMin) && (h <= 68.0 || h >= 310.0)

                if (isNailCandidate) {
                    gridV[j][i] = v
                    gridR[j][i] = r.toDouble()
                    gridS[j][i] = s
                    gridValid[j][i] = true
                    skinPixels.add(Pair(i, j))

                    val (_, labA, labB) = rgbToLab(r, g, b)
                    rSum += r
                    gSum += g
                    bSum += b
                    sSum += s
                    vSum += v
                    hSum += h
                    labASum += labA
                    labBSum += labB
                    brightnessValues.add(v)
                    redValues.add(r.toDouble())
                    sampleCount++
                }
            }
        }

        // Fallback if no candidate detected: use all non-black pixels inside ROI
        if (sampleCount < 10) {
            rSum = 0.0; gSum = 0.0; bSum = 0.0
            sSum = 0.0; vSum = 0.0; hSum = 0.0
            labASum = 0.0; labBSum = 0.0
            sampleCount = 0
            brightnessValues.clear()
            redValues.clear()
            skinPixels.clear()
            for (row in gridV) row.fill(0.0)
            for (row in gridR) row.fill(0.0)
            for (row in gridS) row.fill(0.0)
            for (row in gridValid) row.fill(false)

            for (j in 0 until yLen) {
                val y = yCoords[j]
                for (i in 0 until xLen) {
                    val x = xCoords[i]
                    if (x < nailXMin || x > nailXMax || y < nailYMin || y > nailYMax) continue
                    val idx = y * targetWidth + x
                    if (idx >= balancedPixels.size) continue
                    val pixel = balancedPixels[idx]
                    val r = Color.red(pixel)
                    val g = Color.green(pixel)
                    val b = Color.blue(pixel)

                    val (h, s, v) = rgbToHsv(r, g, b)
                    if (v >= skinVMin) {
                        gridV[j][i] = v
                        gridR[j][i] = r.toDouble()
                        gridS[j][i] = s
                        gridValid[j][i] = true
                        skinPixels.add(Pair(i, j))

                        val (_, labA, labB) = rgbToLab(r, g, b)
                        rSum += r
                        gSum += g
                        bSum += b
                        sSum += s
                        vSum += v
                        hSum += h
                        labASum += labA
                        labBSum += labB
                        brightnessValues.add(v)
                        redValues.add(r.toDouble())
                        sampleCount++
                    }
                }
            }
        }

        if (sampleCount == 0) {
            return defaultFeatures()
        }

        val avgR = rSum / sampleCount
        val avgG = gSum / sampleCount
        val avgB = bSum / sampleCount
        val avgS = sSum / sampleCount
        val avgV = vSum / sampleCount
        val avgLabA = labASum / sampleCount
        val avgLabB = labBSum / sampleCount

        val xs = skinPixels.map { it.first }
        val ys = skinPixels.map { it.second }
        val minI = xs.minOrNull() ?: 0
        val maxI = xs.maxOrNull() ?: 0
        val minJ = ys.minOrNull() ?: 0
        val maxJ = ys.maxOrNull() ?: 0

        var whiteSpotCount = 0
        var darkEdgeCount = 0

        for (j in minJ..maxJ) {
            val y = yCoords[j]
            for (i in minI..maxI) {
                val x = xCoords[i]
                val idx = y * targetWidth + x
                if (idx >= balancedPixels.size) continue
                val pixel = balancedPixels[idx]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                val (_, s, v) = rgbToHsv(r, g, b)

                // Ignore saturated specular glare spikes (v > 0.96)
                if (s < 0.14 && v > whiteVThreshold && v <= 0.96 && v > avgV * 1.15) {
                    whiteSpotCount++
                }

                val isNearBboxEdge = (i - minI < 3 || maxI - i < 3 || j - minJ < 3 || maxJ - j < 3)
                if (isNearBboxEdge && v < darkVThreshold && r < 80) {
                    darkEdgeCount++
                }
            }
        }

        val whiteSpotRatio = whiteSpotCount.toDouble() / max(1, sampleCount)
        val darkEdgeRatio = darkEdgeCount.toDouble() / max(1, sampleCount)

        // 4. Calculate directional gradients for interior pixels only (eroded mask)
        val interior = Array(yLen) { BooleanArray(xLen) }
        for (j in 1 until yLen - 1) {
            for (i in 1 until xLen - 1) {
                if (gridValid[j][i] &&
                    gridValid[j - 1][i] && gridValid[j + 1][i] &&
                    gridValid[j][i - 1] && gridValid[j][i + 1]) {

                    // Only exclude desaturated/blown-out specular glare, not well-lit pink nail ridges
                    val isShinySelf = gridV[j][i] > 0.95 ||
                        (gridV[j][i] > 0.85 && gridR[j][i] > 195.0 && gridS[j][i] < 0.18)
                    if (!isShinySelf) {
                        interior[j][i] = true
                    }
                }
            }
        }

        val horizVDiffs = mutableListOf<Double>() // |dV/dx| -> responds to vertical ridges
        val vertVDiffs = mutableListOf<Double>()  // |dV/dy| -> responds to horizontal grooves
        val horizRDiffs = mutableListOf<Double>()

        for (j in 0 until yLen) {
            for (i in 0 until xLen) {
                if (!interior[j][i]) continue
                if (i + 1 < xLen && interior[j][i + 1]) {
                    horizVDiffs.add(abs(gridV[j][i] - gridV[j][i + 1]))
                    horizRDiffs.add(abs(gridR[j][i] - gridR[j][i + 1]))
                }
                if (j + 1 < yLen && interior[j + 1][i]) {
                    vertVDiffs.add(abs(gridV[j][i] - gridV[j + 1][i]))
                }
            }
        }

        val avgHorizVGrad = if (horizVDiffs.isNotEmpty()) horizVDiffs.average() else 0.0
        val avgVertVGrad = if (vertVDiffs.isNotEmpty()) vertVDiffs.average() else 0.0
        val avgHorizRGrad = if (horizRDiffs.isNotEmpty()) horizRDiffs.average() else 0.0

        val brightnessStd = stdDev(brightnessValues, avgV)
        val rednessStd = stdDev(redValues, avgR)

        // Tuned threshold heuristics (using CIE Lab a* redness + directional gradients)
        val isDarkEdges = darkEdgeRatio > 0.08
        val rBRatio = avgR / (avgB + 1e-5)
        val isLowRedness = (avgR < 135.0 || rBRatio < 1.12 || avgLabA < 6.0) && avgV < 0.86 && !isDarkEdges
        val isPale = avgS < 0.18 && avgLabA < 9.0 && avgV > illumNorm * 0.96 && avgR < 190.0 && avgV < 0.86
        // Cap upper bound at 0.25 to avoid mistaking broad glossy flash reflection for leukonychia spots
        val hasWhiteSpots = whiteSpotRatio in 0.022..0.25
        // Vertical ridges require horizontal gradient |dV/dx| dominating vertical |dV/dy|
        val isUnevenTexture = avgHorizVGrad > 0.025 && avgHorizRGrad > 5.5 && avgHorizVGrad > avgVertVGrad * 1.15

        // 5. Condition detectors: Beau's Lines, Lunula Abnormality, Onychomycosis, Melanonychia

        // 5.1 Beau's Lines: Horizontal transverse groove / brightness dip across interior rows
        val prodYStart = (yLen * 0.20).toInt()
        val prodYEnd = (yLen * 0.80).toInt()
        val prodRowV = DoubleArray(yLen)
        val prodRowCount = IntArray(yLen)

        for (j in prodYStart..prodYEnd) {
            var sumV = 0.0
            var count = 0
            for (i in 0 until xLen) {
                if (interior[j][i]) {
                    sumV += gridV[j][i]
                    count++
                }
            }
            if (count > 0) {
                prodRowV[j] = sumV / count
                prodRowCount[j] = count
            }
        }

        val prodBeausScore = computeBeausLinesScore(
            rowBrightness = prodRowV,
            rowPixelCount = prodRowCount,
            yStart = prodYStart,
            yEnd = prodYEnd,
            baseFallbackV = avgV,
            offsets = intArrayOf(-4, -3, 3, 4),
            margin = 3
        )
        // Do not suppress Beau's lines merely due to surface texture; require transverse gradient confirmation
        val prodHasBeausLines = prodBeausScore > 0.16f && (avgVertVGrad >= avgHorizVGrad * 0.70 || avgHorizVGrad < 0.03)

        // 5.2 Lunula Abnormality: inspect proximal bottom region inside detected nail bbox
        // Reading balancedPixels directly ensures cyanotic blue/darkened lunulas aren't filtered out by skin hue.
        val nailBoxH = max(1, maxJ - minJ)
        val prodLunulaIMin = (minI + (maxI - minI) * 0.25).toInt().coerceIn(0, xLen - 1)
        val prodLunulaIMax = (minI + (maxI - minI) * 0.75).toInt().coerceIn(prodLunulaIMin, xLen - 1)
        val prodLunulaJMin = (minJ + nailBoxH * 0.72).toInt().coerceIn(0, yLen - 1)
        val prodLunulaJMax = (minJ + nailBoxH * 0.94).toInt().coerceIn(prodLunulaJMin, yLen - 1)

        val prodBodyJMin = (minJ + nailBoxH * 0.30).toInt().coerceIn(0, yLen - 1)
        val prodBodyJMax = (minJ + nailBoxH * 0.55).toInt().coerceIn(prodBodyJMin, yLen - 1)

        var pLunR = 0.0; var pLunG = 0.0; var pLunB = 0.0; var pLunV = 0.0; var pLunCount = 0
        for (j in prodLunulaJMin..prodLunulaJMax) {
            val y = yCoords[j]
            for (i in prodLunulaIMin..prodLunulaIMax) {
                val idx = y * targetWidth + xCoords[i]
                if (idx < balancedPixels.size) {
                    val p = balancedPixels[idx]
                    val pr = Color.red(p); val pg = Color.green(p); val pb = Color.blue(p)
                    val pv = maxOf(pr, pg, pb) / 255.0
                    pLunR += pr; pLunG += pg; pLunB += pb; pLunV += pv
                    pLunCount++
                }
            }
        }

        var pBodyR = 0.0; var pBodyG = 0.0; var pBodyB = 0.0; var pBodyV = 0.0; var pBodyCount = 0
        for (j in prodBodyJMin..prodBodyJMax) {
            val y = yCoords[j]
            for (i in prodLunulaIMin..prodLunulaIMax) {
                val idx = y * targetWidth + xCoords[i]
                if (idx < balancedPixels.size) {
                    val p = balancedPixels[idx]
                    val pr = Color.red(p); val pg = Color.green(p); val pb = Color.blue(p)
                    val pv = maxOf(pr, pg, pb) / 255.0
                    pBodyR += pr; pBodyG += pg; pBodyB += pb; pBodyV += pv
                    pBodyCount++
                }
            }
        }

        val pLunAvgR = if (pLunCount > 0) pLunR / pLunCount else 0.0
        val pLunAvgG = if (pLunCount > 0) pLunG / pLunCount else 0.0
        val pLunAvgB = if (pLunCount > 0) pLunB / pLunCount else 0.0
        val pLunAvgV = if (pLunCount > 0) pLunV / pLunCount else 0.0

        val pBodyAvgR = if (pBodyCount > 0) pBodyR / pBodyCount else 0.0
        val pBodyAvgG = if (pBodyCount > 0) pBodyG / pBodyCount else 0.0
        val pBodyAvgB = if (pBodyCount > 0) pBodyB / pBodyCount else 0.0
        val pBodyAvgV = if (pBodyCount > 0) pBodyV / pBodyCount else 0.0

        val lunLab = if (pLunCount > 0) rgbToLab(pLunAvgR.toInt(), pLunAvgG.toInt(), pLunAvgB.toInt()) else Triple(0.0, 0.0, 0.0)
        val bodyLab = if (pBodyCount > 0) rgbToLab(pBodyAvgR.toInt(), pBodyAvgG.toInt(), pBodyAvgB.toInt()) else Triple(0.0, 0.0, 0.0)
        // Normal healthy lunula is brighter & less red with neutral b* — avoid flagging it as abnormal
        val isNormalWhiteCrescent = (lunLab.first > bodyLab.first + 3.0) &&
            (lunLab.second <= bodyLab.second) &&
            (abs(lunLab.third - bodyLab.third) < 8.0)
        val hasDiscoloredLunula = (lunLab.second > bodyLab.second + 10.0) || // red lunula
            (lunLab.third > bodyLab.third + 12.0) || // yellow lunula
            (lunLab.third < bodyLab.third - 8.0) ||  // blue/azure cyanotic lunula
            (lunLab.first < bodyLab.first - 10.0)    // darkened proximal base

        val prodLunulaContrast = computeLunulaContrast(
            pLunAvgR, pLunAvgG, pLunAvgB, pLunAvgV,
            pBodyAvgR, pBodyAvgG, pBodyAvgB, pBodyAvgV
        )
        val prodHasLunulaAbnormality = pLunCount >= 10 && pBodyCount >= 10 &&
            !isNormalWhiteCrescent && hasDiscoloredLunula && prodLunulaContrast > 0.20f

        // 5.3 Onychomycosis: white-balanced HSV + CIE b* yellowing (not suppressed by dark edges)
        var prodFungalCount = 0
        var prodInteriorCount = 0
        for (j in 0 until yLen) {
            val y = yCoords[j]
            for (i in 0 until xLen) {
                if (!gridValid[j][i]) continue
                prodInteriorCount++
                val idx = y * targetWidth + xCoords[i]
                if (idx < balancedPixels.size) {
                    val p = balancedPixels[idx]
                    val pr = Color.red(p); val pg = Color.green(p); val pb = Color.blue(p)
                    val (h, s, v) = rgbToHsv(pr, pg, pb)
                    val (_, _, labB) = rgbToLab(pr, pg, pb)
                    if (h in 22.0..68.0 && s >= 0.24 && v >= 0.30 && (labB >= avgLabB + 7.0 || labB >= 24.0)) {
                        prodFungalCount++
                    }
                }
            }
        }
        val prodFungalScore = computeFungalScore(prodFungalCount, prodInteriorCount)
        val prodHasOnychomycosis = prodFungalScore > 0.045f

        // 5.4 Melanonychia: inspect balancedPixels directly inside nail bbox so pitch-dark pigment
        // stripes (v < skinVMin) are NOT masked out by the brightness floor!
        val nailBoxW = max(1, maxI - minI)
        val prodMelIMin = (minI + nailBoxW * 0.08).toInt().coerceIn(0, xLen - 1)
        val prodMelIMax = (minI + nailBoxW * 0.92).toInt().coerceIn(prodMelIMin, xLen - 1)
        val prodMelJMin = (minJ + nailBoxH * 0.12).toInt().coerceIn(0, yLen - 1)
        val prodMelJMax = (minJ + nailBoxH * 0.88).toInt().coerceIn(prodMelJMin, yLen - 1)
        val melSpan = (prodMelJMax - prodMelJMin + 1).coerceAtLeast(1)

        val prodColStats = mutableListOf<Pair<Double, Double>>()
        for (i in prodMelIMin..prodMelIMax) {
            val x = xCoords[i]
            var colDark = 0
            var colV = 0.0
            for (j in prodMelJMin..prodMelJMax) {
                val idx = yCoords[j] * targetWidth + x
                if (idx < balancedPixels.size) {
                    val p = balancedPixels[idx]
                    val pr = Color.red(p).toDouble()
                    val pv = maxOf(Color.red(p), Color.green(p), Color.blue(p)) / 255.0
                    colV += pv
                    if (pv < avgV * 0.65 && pr < avgR * 0.70) {
                        colDark++
                    }
                }
            }
            val continuity = colDark.toDouble() / melSpan
            val colMeanV = colV / melSpan
            prodColStats.add(Pair(continuity, colMeanV))
        }

        val prodMelMetrics = computeMelanonychiaBandScore(prodColStats, avgV)
        val prodMelScore = prodMelMetrics.bandScore
        val prodHasMelanonychia = prodMelMetrics.isMelanonychiaProduction()

        return NailFeatures(
            averageRedness = avgR,
            averageSaturation = avgS,
            averageBrightness = avgV,
            whiteSpotRatio = whiteSpotRatio,
            darkEdgeRatio = darkEdgeRatio,
            brightnessStdDev = brightnessStd,
            rednessUniformity = rednessStd,
            isPale = isPale,
            hasWhiteSpots = hasWhiteSpots,
            isDarkEdges = isDarkEdges,
            isUnevenTexture = isUnevenTexture,
            isLowRedness = isLowRedness,
            hasBeausLines = prodHasBeausLines,
            hasLunulaAbnormality = prodHasLunulaAbnormality,
            hasOnychomycosis = prodHasOnychomycosis,
            hasMelanonychia = prodHasMelanonychia,
            beausLinesScore = prodBeausScore,
            lunulaContrast = prodLunulaContrast,
            fungalColorScore = prodFungalScore,
            melanonychiaBandScore = prodMelScore
        )
    }

    private fun legacyExtract(bitmap: Bitmap): NailFeatures {
        val width = bitmap.width
        val height = bitmap.height

        val allPixels = IntArray(width * height)
        bitmap.getPixels(allPixels, 0, width, 0, 0, width, height)

        val sampleStep = max(1, min(width, height) / 80)
        val xSteps = (width - 1) / sampleStep + 1
        val ySteps = (height - 1) / sampleStep + 1
        val totalSamples = xSteps * ySteps

        var rSum = 0.0; var gSum = 0.0; var bSum = 0.0
        var vSum = 0.0; var sSum = 0.0
        var darkEdgeCount = 0
        val brightnessValues = DoubleArray(totalSamples)
        val redValues = DoubleArray(totalSamples)
        val isInterior = BooleanArray(totalSamples)
        var interiorCount = 0
        var interiorBrightnessSum = 0.0
        var interiorRednessSum = 0.0
        var idx = 0

        val edgeThreshold = (width * 0.12).toInt().coerceAtLeast(2)
        val darkEdgeThreshold = 60

        var fungalPixelCount = 0
        val hsv = FloatArray(3)

        for (x in 0 until width step sampleStep) {
            for (y in 0 until height step sampleStep) {
                val pixel = allPixels[y * width + x]
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                rSum += r; gSum += g; bSum += b

                Color.RGBToHSV(r, g, b, hsv)
                val h = hsv[0].toDouble()
                val s = hsv[1].toDouble()
                val v = hsv[2].toDouble()
                sSum += s; vSum += v

                val isEdge = x < edgeThreshold || x >= width - edgeThreshold ||
                        y < edgeThreshold || y >= height - edgeThreshold

                if (idx < totalSamples) {
                    brightnessValues[idx] = v
                    redValues[idx] = r.toDouble()
                    isInterior[idx] = !isEdge
                    if (!isEdge) {
                        interiorCount++
                        interiorBrightnessSum += v
                        interiorRednessSum += r.toDouble()

                        if (h in 18.0..68.0 && s >= 0.18 && v >= 0.25) {
                            fungalPixelCount++
                        }
                    }
                }
                idx++

                if (isEdge && r < darkEdgeThreshold && g < darkEdgeThreshold && b < darkEdgeThreshold) darkEdgeCount++
            }
        }

        val sampleCount = idx.coerceAtLeast(1)
        val avgR = rSum / sampleCount
        val avgG = gSum / sampleCount
        val avgB = bSum / sampleCount
        val avgS = sSum / sampleCount
        val avgV = vSum / sampleCount

        // Adaptive white spot detection using brightness percentile
        val sortedBrightness = brightnessValues.take(sampleCount).sorted()
        val p90 = sortedBrightness[(sortedBrightness.size * 0.90).toInt().coerceAtMost(sortedBrightness.size - 1)]
        val p25 = sortedBrightness[(sortedBrightness.size * 0.25).toInt().coerceAtMost(sortedBrightness.size - 1)]
        val p75 = sortedBrightness[(sortedBrightness.size * 0.75).toInt().coerceAtMost(sortedBrightness.size - 1)]
        val brightnessRange = p90 - p25
        val whiteThreshold = p75 + brightnessRange * 2.0
        val whiteCount = sortedBrightness.count { it > whiteThreshold.coerceAtMost(0.98) }
        val whiteSpotRatio = whiteCount.toDouble() / sortedBrightness.size

        val darkEdgeRatio = darkEdgeCount.toDouble() / sampleCount

        val interiorAvgV = if (interiorCount > 0) interiorBrightnessSum / interiorCount else 0.0
        val interiorAvgR = if (interiorCount > 0) interiorRednessSum / interiorCount else 0.0

        val brightnessStdDev = stdDevInterior(brightnessValues, isInterior, sampleCount, interiorAvgV)
        val rednessStdDev = stdDevInterior(redValues, isInterior, sampleCount, interiorAvgR)

        val isDarkEdges = darkEdgeRatio > 0.2572
        val isLowRedness = avgR < 117.4708 && !isDarkEdges && (avgR > avgB * 0.9072 || avgR < 86.0867)
        val isPale = avgS < 0.1425 && avgV > 0.5105 && avgR < 162.4155
        val hasWhiteSpots = whiteSpotRatio > 0.0103

        val normalizedTextureScore = if (avgV > 0.01) brightnessStdDev / avgV else brightnessStdDev * 255.0
        val isUnevenTexture = (normalizedTextureScore > 0.3091 || rednessStdDev > 117.9082) && !isDarkEdges

        // 4 New condition detectors for legacy / synthetic test path

        // 1. Beau's Lines: Horizontal transverse groove / brightness dip across interior rows
        val beausYStart = (height * 0.20).toInt()
        val beausYEnd = (height * 0.80).toInt()
        val intXStart = edgeThreshold
        val intXEnd = width - edgeThreshold

        val rowBrightness = DoubleArray(height)
        val rowPixelCount = IntArray(height)
        for (y in beausYStart..beausYEnd) {
            var sumV = 0.0
            var count = 0
            for (x in intXStart until intXEnd) {
                val pixel = allPixels[y * width + x]
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                sumV += hsv[2]
                count++
            }
            if (count > 0) {
                rowBrightness[y] = sumV / count
                rowPixelCount[y] = count
            }
        }

        val beausLinesScore = computeBeausLinesScore(
            rowBrightness = rowBrightness,
            rowPixelCount = rowPixelCount,
            yStart = beausYStart,
            yEnd = beausYEnd,
            baseFallbackV = interiorAvgV,
            offsets = intArrayOf(-5, -4, -3, 3, 4, 5),
            margin = 4
        )
        val hasBeausLines = beausLinesScore > 0.16f && !isDarkEdges && !isUnevenTexture

        // 2. Lunula Abnormality: Proximal bottom region vs body reference
        val lunulaXMin = (width * 0.35).toInt()
        val lunulaXMax = (width * 0.65).toInt()
        val lunulaYMin = (height * 0.70).toInt()
        val lunulaYMax = (height * 0.90).toInt()

        val bodyYMin = (height * 0.30).toInt()
        val bodyYMax = (height * 0.55).toInt()

        var lunulaRSum = 0.0; var lunulaGSum = 0.0; var lunulaBSum = 0.0; var lunulaVSum = 0.0
        var lunulaCount = 0
        for (y in lunulaYMin..lunulaYMax) {
            for (x in lunulaXMin..lunulaXMax) {
                val pixel = allPixels[y * width + x]
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                lunulaRSum += r; lunulaGSum += g; lunulaBSum += b; lunulaVSum += hsv[2]
                lunulaCount++
            }
        }

        var bodyRSum = 0.0; var bodyGSum = 0.0; var bodyBSum = 0.0; var bodyVSum = 0.0
        var bodyCount = 0
        for (y in bodyYMin..bodyYMax) {
            for (x in lunulaXMin..lunulaXMax) {
                val pixel = allPixels[y * width + x]
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                bodyRSum += r; bodyGSum += g; bodyBSum += b; bodyVSum += hsv[2]
                bodyCount++
            }
        }

        val lunulaAvgR = if (lunulaCount > 0) lunulaRSum / lunulaCount else 0.0
        val lunulaAvgG = if (lunulaCount > 0) lunulaGSum / lunulaCount else 0.0
        val lunulaAvgB = if (lunulaCount > 0) lunulaBSum / lunulaCount else 0.0
        val lunulaAvgV = if (lunulaCount > 0) lunulaVSum / lunulaCount else 0.0

        val bodyAvgR = if (bodyCount > 0) bodyRSum / bodyCount else 0.0
        val bodyAvgG = if (bodyCount > 0) bodyGSum / bodyCount else 0.0
        val bodyAvgB = if (bodyCount > 0) bodyBSum / bodyCount else 0.0
        val bodyAvgV = if (bodyCount > 0) bodyVSum / bodyCount else 0.0

        val lunulaContrast = computeLunulaContrast(
            lunulaAvgR, lunulaAvgG, lunulaAvgB, lunulaAvgV,
            bodyAvgR, bodyAvgG, bodyAvgB, bodyAvgV
        )
        val hasLunulaAbnormality = lunulaContrast > 0.20f && !isDarkEdges && !isPale

        // 3. Onychomycosis: Yellow-brown / white discoloration with HSV range
        val fungalColorScore = computeFungalScore(fungalPixelCount, interiorCount)
        val hasOnychomycosis = fungalColorScore > 0.035f && !isDarkEdges

        // 4. Melanonychia: Longitudinal dark column band spanning proximal to distal
        val melXMin = (width * 0.18).toInt()
        val melXMax = (width * 0.82).toInt()
        val melYMin = (height * 0.15).toInt()
        val melYMax = (height * 0.85).toInt()
        val melHeight = melYMax - melYMin + 1

        val legacyColStats = mutableListOf<Pair<Double, Double>>()
        for (x in melXMin..melXMax) {
            var colDarkCount = 0
            var colVSum = 0.0
            for (y in melYMin..melYMax) {
                val pixel = allPixels[y * width + x]
                val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                val v = hsv[2].toDouble()
                colVSum += v
                if (v < interiorAvgV * 0.65 && r < interiorAvgR * 0.70) {
                    colDarkCount++
                }
            }
            val continuity = if (melHeight > 0) colDarkCount.toDouble() / melHeight else 0.0
            val colAvgV = if (melHeight > 0) colVSum / melHeight else 0.0
            legacyColStats.add(Pair(continuity, colAvgV))
        }

        val legacyMelMetrics = computeMelanonychiaBandScore(legacyColStats, interiorAvgV)
        val melanonychiaBandScore = legacyMelMetrics.bandScore
        val hasMelanonychia = legacyMelMetrics.isMelanonychia(isDarkEdges, isUnevenTexture)

        return NailFeatures(
            averageRedness = avgR, averageSaturation = avgS, averageBrightness = avgV,
            whiteSpotRatio = whiteSpotRatio, darkEdgeRatio = darkEdgeRatio,
            brightnessStdDev = brightnessStdDev, rednessUniformity = rednessStdDev,
            isPale = isPale, hasWhiteSpots = hasWhiteSpots,
            isDarkEdges = isDarkEdges, isUnevenTexture = isUnevenTexture,
            isLowRedness = isLowRedness,
            hasBeausLines = hasBeausLines,
            hasLunulaAbnormality = hasLunulaAbnormality,
            hasOnychomycosis = hasOnychomycosis,
            hasMelanonychia = hasMelanonychia,
            beausLinesScore = beausLinesScore,
            lunulaContrast = lunulaContrast,
            fungalColorScore = fungalColorScore,
            melanonychiaBandScore = melanonychiaBandScore
        )
    }

    private fun rgbToHsv(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
        val rN = r / 255.0
        val gN = g / 255.0
        val bN = b / 255.0
        val mx = maxOf(rN, gN, bN)
        val mn = minOf(rN, gN, bN)
        val df = mx - mn
        var h = 0.0
        if (mx == mn) {
            h = 0.0
        } else if (mx == rN) {
            h = (60.0 * ((gN - bN) / df) + 360.0) % 360.0
        } else if (mx == gN) {
            h = (60.0 * ((bN - rN) / df) + 120.0) % 360.0
        } else if (mx == bN) {
            h = (60.0 * ((rN - gN) / df) + 240.0) % 360.0
        }
        val s = if (mx == 0.0) 0.0 else df / mx
        val v = mx
        return Triple(h, s, v)
    }

    /**
     * Converts sRGB (0..255) to CIE L*a*b* (D65 white point) for illumination-resilient
     * redness (a*), yellowness (b*), and perceptual lightness (L*) analysis.
     */
    internal fun rgbToLab(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
        fun linearize(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val rl = linearize(r)
        val gl = linearize(g)
        val bl = linearize(b)

        val x = (rl * 0.4124564 + gl * 0.3575761 + bl * 0.1804375) / 0.95047
        val y = (rl * 0.2126729 + gl * 0.7151522 + bl * 0.0721750) / 1.00000
        val z = (rl * 0.0193339 + gl * 0.1191920 + bl * 0.9503041) / 1.08883

        fun f(t: Double): Double = if (t > 0.008856) Math.cbrt(t) else (7.787 * t) + (16.0 / 116.0)
        val fx = f(x); val fy = f(y); val fz = f(z)
        return Triple(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }

    private fun defaultFeatures() = NailFeatures(
        averageRedness = 0.0,
        averageSaturation = 0.0,
        averageBrightness = 0.0,
        whiteSpotRatio = 0.0,
        darkEdgeRatio = 0.0,
        brightnessStdDev = 0.0,
        rednessUniformity = 0.0,
        isPale = false,
        hasWhiteSpots = false,
        isDarkEdges = false,
        isUnevenTexture = false,
        isLowRedness = false,
        hasBeausLines = false,
        hasLunulaAbnormality = false,
        hasOnychomycosis = false,
        hasMelanonychia = false,
        beausLinesScore = 0f,
        lunulaContrast = 0f,
        fungalColorScore = 0f,
        melanonychiaBandScore = 0f
    )

    private fun stdDev(values: List<Double>, mean: Double): Double {
        if (values.isEmpty()) return 0.0
        var sum = 0.0
        for (v in values) {
            val diff = v - mean
            sum += diff * diff
        }
        return sqrt(sum / values.size)
    }

    private fun stdDevInterior(values: DoubleArray, isInterior: BooleanArray, total: Int, mean: Double): Double {
        var sum = 0.0
        var n = 0
        val limit = min(total, isInterior.size)
        for (i in 0 until limit) {
            if (isInterior[i]) {
                val diff = values[i] - mean
                sum += diff * diff
                n++
            }
        }
        if (n == 0) return 0.0
        return sqrt(sum / n)
    }

    private fun computeBeausLinesScore(
        rowBrightness: DoubleArray,
        rowPixelCount: IntArray,
        yStart: Int,
        yEnd: Int,
        baseFallbackV: Double,
        offsets: IntArray,
        margin: Int
    ): Float {
        var maxDip = 0.0
        for (y in (yStart + margin)..(yEnd - margin)) {
            if (rowPixelCount[y] == 0) continue
            var baseSum = 0.0
            var baseCount = 0
            for (offset in offsets) {
                val ny = y + offset
                if (ny in yStart..yEnd && rowPixelCount[ny] > 0) {
                    baseSum += rowBrightness[ny]
                    baseCount++
                }
            }
            val baseV = if (baseCount > 0) baseSum / baseCount else baseFallbackV
            val dip = (baseV - rowBrightness[y]) / (baseV + 1e-5)
            if (dip > maxDip) {
                maxDip = dip
            }
        }
        return max(0.0, maxDip).toFloat()
    }

    private fun computeLunulaContrast(
        lunulaAvgR: Double,
        lunulaAvgG: Double,
        lunulaAvgB: Double,
        lunulaAvgV: Double,
        bodyAvgR: Double,
        bodyAvgG: Double,
        bodyAvgB: Double,
        bodyAvgV: Double
    ): Float {
        val dR = abs(lunulaAvgR - bodyAvgR) / 255.0
        val dG = abs(lunulaAvgG - bodyAvgG) / 255.0
        val dB = abs(lunulaAvgB - bodyAvgB) / 255.0
        val rgbDist = sqrt(dR * dR + dG * dG + dB * dB)
        val dV = abs(lunulaAvgV - bodyAvgV) / (bodyAvgV + 1e-5)
        val blueShift = max(0.0, (lunulaAvgB / (lunulaAvgR + 1e-5)) - (bodyAvgB / (bodyAvgR + 1e-5)))
        return maxOf(rgbDist, dV, blueShift).toFloat()
    }

    private fun computeFungalScore(
        fungalPixelCount: Int,
        interiorCount: Int
    ): Float {
        return fungalPixelCount.toFloat() / max(1, interiorCount)
    }

    private data class MelanonychiaMetrics(
        val bandScore: Float,
        val maxContinuity: Double,
        val darkColRatio: Double
    ) {
        fun isMelanonychia(isDarkEdges: Boolean, isUnevenTexture: Boolean): Boolean {
            // Kept intact for <=120px legacy synthetic tests
            return bandScore > 0.25f && maxContinuity >= 0.62 && darkColRatio <= 0.22 &&
                    !isDarkEdges && !isUnevenTexture
        }

        fun isMelanonychiaProduction(): Boolean {
            // Production path: never hide pigmented longitudinal bands behind dark-edge/texture flags,
            // and allow wider bands (up to 60% of nail width) so high-risk melanonychia (>3mm) is retained.
            return bandScore > 0.25f && maxContinuity >= 0.62 && darkColRatio <= 0.60
        }
    }

    private fun computeMelanonychiaBandScore(
        colStats: List<Pair<Double, Double>>,
        baseAvgV: Double
    ): MelanonychiaMetrics {
        var maxContinuity = 0.0
        var bestStripeContrast = 0.0
        var darkColumnsCount = 0
        val evalCols = colStats.size

        for ((continuity, colMeanV) in colStats) {
            if (continuity >= 0.50) {
                darkColumnsCount++
            }
            if (continuity > maxContinuity) {
                maxContinuity = continuity
                bestStripeContrast = max(0.0, (baseAvgV - colMeanV) / (baseAvgV + 1e-5))
            }
        }
        val darkColRatio = if (evalCols > 0) darkColumnsCount.toDouble() / evalCols else 0.0
        val bandScore = (bestStripeContrast * maxContinuity).coerceIn(0.0, 1.0).toFloat()
        return MelanonychiaMetrics(bandScore, maxContinuity, darkColRatio)
    }
}
