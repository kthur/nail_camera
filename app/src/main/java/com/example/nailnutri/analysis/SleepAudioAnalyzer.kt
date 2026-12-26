package com.example.nailnutri.analysis

import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

object SleepAudioAnalyzer {

    const val DEFAULT_SAMPLE_RATE = 16000
    private const val SNORE_LOW_HZ = 80.0
    private const val SNORE_HIGH_HZ = 500.0
    private const val APNEA_SILENCE_DB = 28.0
    private const val SNORE_DB_THRESHOLD = 42.0
    private const val FRAME_SIZE = 512

    /**
     * Radix-2 Cooley-Tukey iterative FFT in-place (size must be power of 2).
     */
    internal fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val angle = -2.0 * PI / len
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    internal fun snoreBandBins(sampleRate: Int, frameSize: Int = FRAME_SIZE): IntRange {
        val safeRate = sampleRate.coerceAtLeast(1000)
        val binLow = (SNORE_LOW_HZ * frameSize / safeRate).toInt().coerceAtLeast(1)
        val binHigh = (SNORE_HIGH_HZ * frameSize / safeRate).toInt().coerceAtMost(frameSize / 2 - 1)
        return binLow..maxOf(binLow, binHigh)
    }

    /**
     * Analyzes continuous PCM-16 audio samples using an explicit [sampleRate]
     * (fixing the historical 8kHz-recorded vs 16kHz-assumed 2x frequency shift bug).
     */
    fun analyzeAudioBuffer(
        audioSamples: ShortArray,
        imagePath: String,
        sampleRate: Int = DEFAULT_SAMPLE_RATE
    ): NailAnalysisResult {
        val safeSampleRate = sampleRate.coerceAtLeast(1000)
        val length = audioSamples.size
        if (length == 0) return buildHealthyResult(imagePath, 0.0, 30.0, 0.0, safeSampleRate)

        // 1. Overall RMS loudness (unwindowed, raw PCM amplitude scale consistent with thresholds)
        var sumSq = 0.0
        for (sample in audioSamples) {
            val v = sample.toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / length)
        val overallDb = (20.0 * log10(rms + 1e-5)).coerceIn(10.0, 100.0)
        val durationSec = length.toDouble() / safeSampleRate

        if (length < FRAME_SIZE) {
            return buildHealthyResult(imagePath, 0.0, overallDb, 0.0, safeSampleRate)
        }

        // 2. Overlapping Hann-windowed Radix-2 FFT
        val hopSize = FRAME_SIZE / 2
        val hannWindow = DoubleArray(FRAME_SIZE) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (FRAME_SIZE - 1))) }
        val binRange = snoreBandBins(safeSampleRate, FRAME_SIZE)

        var totalSnoreEnergy = 0.0
        var totalSpectrumEnergy = 0.0
        var silentFrameCount = 0
        var totalFrameCount = 0
        var currentSilentRun = 0
        var maxSilentRun = 0
        var peakToMedianSum = 0.0

        val real = DoubleArray(FRAME_SIZE)
        val imag = DoubleArray(FRAME_SIZE)

        var frameStart = 0
        while (frameStart + FRAME_SIZE <= length) {
            // Unwindowed frame RMS avoids Hann attenuation bias in silence detection
            var rawFrameSumSq = 0.0
            for (i in 0 until FRAME_SIZE) {
                val s = audioSamples[frameStart + i].toDouble()
                rawFrameSumSq += s * s
                real[i] = s * hannWindow[i]
                imag[i] = 0.0
            }
            val frameRms = sqrt(rawFrameSumSq / FRAME_SIZE)
            val frameDb = (20.0 * log10(frameRms + 1e-5)).coerceIn(0.0, 100.0)
            if (frameDb < APNEA_SILENCE_DB) {
                silentFrameCount++
                currentSilentRun++
                if (currentSilentRun > maxSilentRun) maxSilentRun = currentSilentRun
            } else {
                currentSilentRun = 0
            }
            totalFrameCount++

            fft(real, imag)

            val halfSize = FRAME_SIZE / 2
            var snoreEnergy = 0.0
            var specEnergy = 0.0
            val snoreBinPowers = mutableListOf<Double>()
            var peakSnoreBinPower = 0.0
            for (k in 1 until halfSize) {
                val mag2 = real[k] * real[k] + imag[k] * imag[k]
                specEnergy += mag2
                if (k in binRange) {
                    snoreEnergy += mag2
                    snoreBinPowers.add(mag2)
                    if (mag2 > peakSnoreBinPower) peakSnoreBinPower = mag2
                }
            }
            if (snoreBinPowers.isNotEmpty()) {
                snoreBinPowers.sort()
                val medianBin = snoreBinPowers[snoreBinPowers.size / 2].coerceAtLeast(1e-9)
                peakToMedianSum += (peakSnoreBinPower / medianBin).coerceAtMost(100.0)
            }
            totalSnoreEnergy += snoreEnergy
            totalSpectrumEnergy += specEnergy
            frameStart += hopSize
        }

        val sber = if (totalSpectrumEnergy > 0.0) totalSnoreEnergy / totalSpectrumEnergy else 0.0
        val avgPeakToMedian = if (totalFrameCount > 0) peakToMedianSum / totalFrameCount else 1.0
        val silenceRatio = if (totalFrameCount > 0) silentFrameCount.toDouble() / totalFrameCount else 0.0
        val maxSilentSec = maxSilentRun * hopSize.toDouble() / safeSampleRate

        // Require harmonic/peaked snore structure (peak/median >= 4.0) to reject flat broadband fan/AC noise
        val isSnoring = sber > 0.35 && overallDb > SNORE_DB_THRESHOLD && avgPeakToMedian >= 4.0
        // Require non-trivial snore energy + significant quiet pauses (clinical apnea needs >=10s cessation)
        val hasApneaPattern = isSnoring && (maxSilentSec >= 10.0 || (durationSec < 15.0 && silenceRatio > 0.30)) && overallDb > 35.0
        val snorePercentage = (sber * 100.0).coerceIn(0.0, 100.0)

        val dateStr = DateUtils.nowFormatted()
        val mockId = UUID.randomUUID().toString()

        return when {
            hasApneaPattern -> buildSnoreApneaResult(
                mockId, dateStr, imagePath, overallDb, snorePercentage, silenceRatio * 100, durationSec, maxSilentSec, safeSampleRate
            )
            isSnoring -> buildSnoreResult(
                mockId, dateStr, imagePath, overallDb, snorePercentage, durationSec, safeSampleRate
            )
            else -> buildHealthyResult(
                imagePath, snorePercentage, overallDb, silenceRatio * 100, safeSampleRate
            )
        }
    }

    private fun buildSnoreApneaResult(
        id: String,
        dateStr: String,
        imagePath: String,
        db: Double,
        snorePct: Double,
        silencePct: Double,
        durationSec: Double,
        maxSilentSec: Double,
        sampleRate: Int
    ): NailAnalysisResult {
        val shortClipNote = if (durationSec < 15.0) {
            " (※ 현재 측정 ${String.format(Locale.US, "%.1f", durationSec)}초는 단기 체험 결과로, 임상적 무호흡(10초 이상 무호흡) 확진이 아닙니다.)"
        } else {
            ""
        }
        return NailAnalysisResult(
            id = id,
            date = dateStr,
            imagePath = imagePath,
            symptoms = listOf(
                "수면 무호흡 위험 감지 — 코골이 주파수 점유율 ${String.format(Locale.US, "%.1f", snorePct)}% / 정적 구간 ${String.format(Locale.US, "%.1f", silencePct)}% (최장 ${String.format(Locale.US, "%.1f", maxSilentSec)}초)",
                "호흡음 평균 음압: ${String.format(Locale.US, "%.1f", db)} dB (${sampleRate / 1000}kHz FFT)"
            ),
            deficientNutrients = listOf(
                NutrientDetail(
                    "비타민 D", "Moderate",
                    "FFT 스펙트럼 분석에서 ${String.format(Locale.US, "%.1f", snorePct)}%의 에너지가 코골이 주파수 대역(80–500 Hz)에 집중되어 있습니다. 비타민 D는 상기도 평활근 긴장을 조절하며 결핍 시 코골이·무호흡이 악화될 수 있습니다.",
                    listOf("연어", "고등어", "달걀노른자", "버섯", "우유")
                ),
                NutrientDetail(
                    "마그네슘", "Moderate",
                    "정적 구간이 ${String.format(Locale.US, "%.1f", silencePct)}%로 높아 불규칙 호흡이 의심됩니다. 마그네슘은 근신경 이완 및 수면 질 개선에 도움을 줍니다.",
                    listOf("아몬드", "귀리", "시금치", "바나나", "두부")
                )
            ),
            sufficientNutrients = emptyList(),
            overallAdvice = "FFT 기반 수면 음향 분석 결과 코골이 주파수 에너지(80–500 Hz) 비율이 ${String.format(Locale.US, "%.1f", snorePct)}%이며 정적 구간이 ${String.format(Locale.US, "%.1f", silencePct)}%로 감지되었습니다. 비타민 D와 마그네슘 균형을 점검하시고, 수면 중 잦은 호흡 중단이 동반되면 수면다원검사를 권장합니다.$shortClipNote"
        )
    }

    private fun buildSnoreResult(
        id: String,
        dateStr: String,
        imagePath: String,
        db: Double,
        snorePct: Double,
        durationSec: Double,
        sampleRate: Int
    ): NailAnalysisResult = NailAnalysisResult(
        id = id,
        date = dateStr,
        imagePath = imagePath,
        symptoms = listOf(
            "코골이 감지 — 코골이 주파수 점유율 ${String.format(Locale.US, "%.1f", snorePct)}% (80–500 Hz 대역)",
            "호흡음 평균 음압: ${String.format(Locale.US, "%.1f", db)} dB (${String.format(Locale.US, "%.1f", durationSec)}초, ${sampleRate / 1000}kHz FFT)"
        ),
        deficientNutrients = listOf(
            NutrientDetail(
                "비타민 D", "Mild",
                "FFT 스펙트럼에서 코골이 주파수 대역(80–500 Hz) 에너지 비율이 ${String.format(Locale.US, "%.1f", snorePct)}%로 감지되었습니다. 비타민 D 보충으로 상기도 근육 이완 조절을 개선할 수 있습니다.",
                listOf("연어", "고등어", "달걀노른자", "버섯")
            )
        ),
        sufficientNutrients = emptyList(),
        overallAdvice = "수면 음향 FFT 분석 결과 코골이 주파수 대역 에너지 비율이 ${String.format(Locale.US, "%.1f", snorePct)}%로 경도 코골이 신호가 감지되었습니다. 비타민 D 및 마그네슘 보충과 측면 수면 자세를 권장합니다."
    )

    private fun buildHealthyResult(
        imagePath: String,
        snorePct: Double,
        db: Double,
        silencePct: Double,
        sampleRate: Int
    ): NailAnalysisResult {
        val dateStr = DateUtils.nowFormatted()
        return NailAnalysisResult(
            id = UUID.randomUUID().toString(),
            date = dateStr,
            imagePath = imagePath,
            symptoms = listOf("안정적인 호흡음 — FFT 코골이 대역 점유율 ${String.format(Locale.US, "%.1f", snorePct)}% / 음압 ${String.format(Locale.US, "%.1f", db)} dB (${sampleRate / 1000}kHz)"),
            deficientNutrients = emptyList(),
            sufficientNutrients = listOf(
                SufficientNutrientDetail(
                    "비타민 D & 마그네슘",
                    "FFT 스펙트럼 분석에서 코골이 주파수 대역(80–500 Hz) 에너지 점유율이 ${String.format(Locale.US, "%.1f", snorePct)}%로 낮으며 안정적인 호흡 패턴이 확인됩니다.",
                    "근육 수축 조절 및 멜라토닌 수면 신경 활성화"
                )
            ),
            overallAdvice = "FFT 기반 수면 음향 분석 결과 코골이 주파수 에너지 비율이 ${String.format(Locale.US, "%.1f", snorePct)}%로 양호하며 호흡 패턴이 규칙적입니다. 비타민 D와 마그네슘 균형이 잘 유지되고 있습니다."
        )
    }
}
