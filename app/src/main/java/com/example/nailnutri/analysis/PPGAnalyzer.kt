package com.example.nailnutri.analysis

import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

object PPGAnalyzer {

    /**
     * 2nd-order IIR Bandpass Filter (legacy 0.5–4.0 Hz @ 30fps coefficients retained for unit test compatibility).
     */
    class BandpassFilter {
        private var x1 = 0.0; private var x2 = 0.0
        private var y1 = 0.0; private var y2 = 0.0

        private val b0 = 0.067455
        private val b1 = 0.0
        private val b2 = -0.067455
        private val a1 = -1.14298
        private val a2 = 0.41280

        fun process(sample: Double): Double {
            val output = b0 * sample + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = sample
            y2 = y1; y1 = output
            return output
        }

        fun reset() { x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0 }
    }

    /**
     * Bilinear-transformed 2nd-order Butterworth HPF/LPF biquad filter tuned to the actual sample rate.
     */
    private class BiquadFilter(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var x1 = 0.0; private var x2 = 0.0
        private var y1 = 0.0; private var y2 = 0.0

        fun process(sample: Double): Double {
            val y = b0 * sample + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = sample
            y2 = y1; y1 = y
            return y
        }

        fun reset() { x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0 }

        companion object {
            fun butterworthLowPass(cutoffHz: Double, fs: Double): BiquadFilter {
                val fc = cutoffHz.coerceIn(0.1, fs * 0.45)
                val k = tan(PI * fc / fs)
                val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)
                val b0 = k * k * norm
                val b1 = 2.0 * b0
                val b2 = b0
                val a1 = 2.0 * (k * k - 1.0) * norm
                val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm
                return BiquadFilter(b0, b1, b2, a1, a2)
            }

            fun butterworthHighPass(cutoffHz: Double, fs: Double): BiquadFilter {
                val fc = cutoffHz.coerceIn(0.05, fs * 0.45)
                val k = tan(PI * fc / fs)
                val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)
                val b0 = norm
                val b1 = -2.0 * norm
                val b2 = norm
                val a1 = 2.0 * (k * k - 1.0) * norm
                val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm
                return BiquadFilter(b0, b1, b2, a1, a2)
            }
        }
    }

    /**
     * Zero-phase forward-backward bandpass filtering (0.65–3.5 Hz, i.e., 39–210 BPM)
     * adapted dynamically to the actual camera capture frame rate.
     */
    internal fun zeroPhaseBandpass(signal: DoubleArray, sampleRateFps: Double): DoubleArray {
        val fs = sampleRateFps.coerceIn(10.0, 120.0)
        val n = signal.size
        if (n < 12) return signal.copyOf()

        // Remove DC mean first to prevent startup transients
        val mean = signal.average()
        val centered = DoubleArray(n) { signal[it] - mean }

        val hpF = BiquadFilter.butterworthHighPass(0.65, fs)
        val lpF = BiquadFilter.butterworthLowPass(3.5, fs)
        val forward = DoubleArray(n) { i -> lpF.process(hpF.process(centered[i])) }

        val hpB = BiquadFilter.butterworthHighPass(0.65, fs)
        val lpB = BiquadFilter.butterworthLowPass(3.5, fs)
        val output = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            output[i] = lpB.process(hpB.process(forward[i]))
        }
        return output
    }

    /**
     * Parabolic sub-sample peak refinement returning refined fractional sample index.
     */
    internal fun refinePeakSubSample(yPrev: Double, yCurr: Double, yNext: Double, idx: Int): Double {
        val denom = yPrev - 2.0 * yCurr + yNext
        if (abs(denom) < 1e-9) return idx.toDouble()
        val delta = (0.5 * (yPrev - yNext) / denom).coerceIn(-0.5, 0.5)
        return idx + delta
    }

    private fun interpolateTimestampMs(timeStamps: LongArray, fractionalIdx: Double): Double {
        val n = timeStamps.size
        if (n == 0) return 0.0
        if (fractionalIdx <= 0.0) return timeStamps.first().toDouble()
        if (fractionalIdx >= n - 1) return timeStamps.last().toDouble()
        val i0 = fractionalIdx.toInt()
        val frac = fractionalIdx - i0
        return timeStamps[i0] + frac * (timeStamps[i0 + 1] - timeStamps[i0])
    }

    fun analyzePPG(redMeanBuffer: DoubleArray, timeStamps: LongArray, imagePath: String): NailAnalysisResult {
        val size = minOf(redMeanBuffer.size, timeStamps.size)
        if (size < 120) {
            return buildInsufficientQualityResult(
                imagePath,
                "측정 데이터 부족 (${size} 프레임) — 손가락을 흔들리지 않게 유지하고 15초 이상 측정해 주세요."
            )
        }

        // 1. Estimate true sample rate from monotonic capture timestamps
        val totalDurationMs = (timeStamps[size - 1] - timeStamps[0]).toDouble()
        val sampleRateFps = if (totalDurationMs > 0.0) {
            ((size - 1) * 1000.0 / totalDurationMs).coerceIn(10.0, 120.0)
        } else {
            30.0
        }

        // 2. Zero-phase bandpass filter tuned to actual FPS
        val signal = if (redMeanBuffer.size == size) redMeanBuffer else redMeanBuffer.copyOf(size)
        val filtered = zeroPhaseBandpass(signal, sampleRateFps)

        // 3. Adaptive noise threshold: 60th percentile of |filtered|
        val absSorted = DoubleArray(size) { abs(filtered[it]) }.apply { sort() }
        val noiseThreshold = absSorted[(size * 0.60).toInt()].coerceAtLeast(1e-4)

        // 4. Coarse BPM via normalized autocorrelation (fix Double.MIN_VALUE -> -Double.MAX_VALUE)
        val minLag = (sampleRateFps * 60.0 / 180.0).toInt().coerceAtLeast(3)
        val maxLag = (sampleRateFps * 60.0 / 40.0).toInt().coerceAtMost(size / 2)

        var zeroLagEnergy = 0.0
        for (i in 0 until size) zeroLagEnergy += filtered[i] * filtered[i]
        if (zeroLagEnergy < 1e-8) {
            return buildInsufficientQualityResult(
                imagePath,
                "맥파 신호 변동이 너무 작습니다. 플래시와 렌즈에 손가락 끝을 밀착한 뒤 다시 측정해 주세요."
            )
        }

        var bestLag = (sampleRateFps * 60.0 / 75.0).toInt().coerceIn(minLag, maxLag)
        var bestNormCorr = -Double.MAX_VALUE
        for (lag in minLag..maxLag) {
            var corr = 0.0
            val n = size - lag
            var e1 = 0.0
            var e2 = 0.0
            for (i in 0 until n) {
                val a = filtered[i]
                val b = filtered[i + lag]
                corr += a * b
                e1 += a * a
                e2 += b * b
            }
            val norm = corr / (sqrt(e1 * e2) + 1e-12)
            if (norm > bestNormCorr) {
                bestNormCorr = norm
                bestLag = lag
            }
        }

        // Signal quality gate: weak periodicity indicates motion artifacts / poor finger contact
        if (bestNormCorr < 0.35) {
            return buildInsufficientQualityResult(
                imagePath,
                "움직임 잡음 또는 접촉 불량으로 맥파 주기성이 낮습니다 (SQI: ${String.format(Locale.US, "%.2f", bestNormCorr)}). 손가락을 편안히 대고 재측정해 주세요."
            )
        }

        val refractoryFrames = (bestLag * 0.60).toInt().coerceAtLeast(minLag)

        // 5. Peak detection with parabolic sub-sample timing interpolation
        val peakTimesMs = mutableListOf<Double>()
        var lastPeakIdx = -refractoryFrames

        for (i in 2 until size - 2) {
            val v = filtered[i]
            if (v < noiseThreshold) continue
            if (v > filtered[i - 1] && v > filtered[i - 2] &&
                v > filtered[i + 1] && v > filtered[i + 2]
            ) {
                if ((i - lastPeakIdx) >= refractoryFrames) {
                    val refinedIdx = refinePeakSubSample(filtered[i - 1], v, filtered[i + 1], i)
                    peakTimesMs.add(interpolateTimestampMs(timeStamps, refinedIdx))
                    lastPeakIdx = i
                }
            }
        }

        // 6. Physiological RR intervals with adjacency tracking for accurate RMSSD
        data class IndexedRR(val beatIndex: Int, val rrMs: Double)
        val rawRRs = mutableListOf<IndexedRR>()
        for (k in 0 until peakTimesMs.size - 1) {
            val intervalMs = peakTimesMs[k + 1] - peakTimesMs[k]
            if (intervalMs in 333.0..1500.0) {
                rawRRs.add(IndexedRR(k, intervalMs))
            }
        }

        if (rawRRs.size < 4) {
            return buildInsufficientQualityResult(
                imagePath,
                "안정적인 심박 피크가 부족합니다 (${rawRRs.size}회). 손가락을 떼지 말고 다시 측정해 주세요."
            )
        }

        // Outlier rejection: drop RR intervals deviating > 30% from median
        val medianRR = rawRRs.map { it.rrMs }.sorted()[rawRRs.size / 2]
        val filteredRRs = rawRRs.filter { abs(it.rrMs - medianRR) / medianRR <= 0.30 }
        if (filteredRRs.size < 4) {
            return buildInsufficientQualityResult(
                imagePath,
                "심박 간격 변동이 비정상적으로 커서(잡음 의심) 재측정이 필요합니다."
            )
        }

        val rrValues = filteredRRs.map { it.rrMs }
        val avgRRI = rrValues.average()
        val bpm = (60000.0 / avgRRI).toInt().coerceIn(40, 180)

        var varianceSum = 0.0
        for (rri in rrValues) varianceSum += (rri - avgRRI) * (rri - avgRRI)
        val sdnn = sqrt(varianceSum / (rrValues.size - 1))

        // Only compute successive differences across truly ADJACENT beats (no gaps from removed outliers!)
        var rmssdSum = 0.0
        var adjacentPairs = 0
        for (k in 0 until filteredRRs.size - 1) {
            if (filteredRRs[k + 1].beatIndex == filteredRRs[k].beatIndex + 1) {
                val diff = filteredRRs[k + 1].rrMs - filteredRRs[k].rrMs
                rmssdSum += diff * diff
                adjacentPairs++
            }
        }
        val rmssd = if (adjacentPairs > 0) sqrt(rmssdSum / adjacentPairs) else sdnn

        val stressLevel = ((110.0 - (sdnn * 0.6 + rmssd * 0.4)) * 1.1).coerceIn(10.0, 95.0).toInt()
        val isMineralDeficient = sdnn < 32.0

        val dateStr = DateUtils.nowFormatted()
        val mockId = UUID.randomUUID().toString()
        val qualityPct = (bestNormCorr * 100.0).coerceIn(0.0, 100.0).toInt()
        val shortNote = if (totalDurationMs < 25000.0) " (단기 측정 참고치)" else ""

        return if (isMineralDeficient) {
            NailAnalysisResult(
                id = mockId,
                date = dateStr,
                imagePath = imagePath,
                symptoms = listOf(
                    "자율신경 긴장 / 낮은 HRV (마그네슘/칼슘 점검 권장)",
                    "BPM: $bpm, HRV(SDNN): ${String.format(Locale.US, "%.1f", sdnn)}ms, RMSSD: ${String.format(Locale.US, "%.1f", rmssd)}ms"
                ),
                deficientNutrients = listOf(
                    NutrientDetail(
                        "마그네슘", "Moderate",
                        "심박 변이도(HRV SDNN: ${String.format(Locale.US, "%.1f", sdnn)}ms)가 기준치(32ms)를 하회하여 스트레스·자율신경 긴장 완화를 위한 마그네슘 점검이 권장됩니다.",
                        listOf("귀리", "아몬드", "바나나", "호박씨")
                    ),
                    NutrientDetail(
                        "칼슘", "Moderate",
                        "심근·신경 흥분 조절에 관여하는 칼슘 균형 점검이 도움이 될 수 있습니다.",
                        listOf("우유", "치즈", "멸치", "두부")
                    )
                ),
                sufficientNutrients = emptyList(),
                overallAdvice = "PPG 광혈류 분석 결과 BPM $bpm, HRV(SDNN ${String.format(Locale.US, "%.1f", sdnn)}ms, RMSSD ${String.format(Locale.US, "%.1f", rmssd)}ms)$shortNote 로 긴장 상태가 감지되었습니다. 수면·카페인·스트레스 요인도 HRV에 크게 영향을 주므로 마그네슘·칼슘 식단과 함께 휴식 후 재측정해 보세요.",
                confidence = (bestNormCorr).toFloat().coerceIn(0f, 1f)
            )
        } else {
            buildDefaultResult(imagePath, bpm, sdnn, rmssd, stressLevel, qualityPct, bestNormCorr.toFloat())
        }
    }

    private fun buildInsufficientQualityResult(imagePath: String, reason: String): NailAnalysisResult {
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = DateUtils.nowFormatted(),
            imagePath = imagePath,
            symptoms = listOf("신호 품질 부족 (재측정 필요)"),
            deficientNutrients = emptyList(),
            sufficientNutrients = emptyList(),
            overallAdvice = reason,
            confidence = 0f
        )
    }

    private fun buildDefaultResult(
        imagePath: String,
        bpm: Int,
        sdnn: Double,
        rmssd: Double,
        stressLevel: Int,
        qualityPct: Int,
        confidence: Float
    ): NailAnalysisResult {
        val dateStr = DateUtils.nowFormatted()
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = dateStr,
            imagePath = imagePath,
            symptoms = listOf("BPM: $bpm, HRV: ${String.format(Locale.US, "%.1f", sdnn)}ms (정상, SQI ${qualityPct}%)"),
            deficientNutrients = emptyList(),
            sufficientNutrients = listOf(
                SufficientNutrientDetail(
                    "마그네슘 & 칼슘",
                    "심박 조율 변이가 유연하며 자율신경계 긴장도가 양호합니다 (RMSSD ${String.format(Locale.US, "%.1f", rmssd)}ms).",
                    "신경 안정 및 혈관 이완 작용 보장"
                )
            ),
            overallAdvice = "광혈류(PPG) 분석 결과 BPM $bpm, SDNN ${String.format(Locale.US, "%.1f", sdnn)}ms, 스트레스 지수 $stressLevel 로 안정적인 범위입니다. 현재의 수분·미네랄 섭취와 휴식 패턴을 유지해 주세요.",
            confidence = confidence.coerceIn(0f, 1f)
        )
    }
}
