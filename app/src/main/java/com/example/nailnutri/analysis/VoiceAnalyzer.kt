package com.example.nailnutri.analysis

import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.SufficientNutrientDetail
import com.example.nailnutri.util.DateUtils
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

object VoiceAnalyzer {

    const val DEFAULT_SAMPLE_RATE = 16000

    fun analyzeVoice(audioSamples: ShortArray, imagePath: String): NailAnalysisResult {
        return analyzeVoiceWithText(
            recognizedText = "",
            audioSamples = audioSamples,
            imagePath = imagePath,
            sampleRate = 8000
        )
    }

    fun analyzeVoiceWithText(
        recognizedText: String,
        audioSamples: ShortArray? = null,
        imagePath: String = "voice_analysis_record.wav",
        sampleRate: Int = 8000
    ): NailAnalysisResult {
        val safeRate = sampleRate.coerceIn(4000, 48000)
        val dateStr = DateUtils.nowFormatted()
        val mockId = UUID.randomUUID().toString()

        // 1. STT text symptom parsing
        val symptomResult = if (recognizedText.isNotBlank()) {
            SymptomNutrientEngine.analyzeSymptomText(recognizedText)
        } else {
            null
        }

        // 2. Acoustic Jitter / Shimmer analysis with VAD + normalized autocorrelation (70–400 Hz)
        var jitter = 0.0
        var shimmer = 0.0
        var voicedFrameCount = 0
        var isFatiguedByAudio = false
        val minSamplesForAudio = (safeRate * 0.25).toInt()

        if (audioSamples != null && audioSamples.size >= minSamplesForAudio) {
            val frameSize = (safeRate * 0.032).toInt().coerceIn(256, 1024) // ~32ms window
            val hopSize = frameSize / 2
            val minLag = (safeRate / 400.0).toInt().coerceAtLeast(8)  // 400 Hz max (female/high voice)
            val maxLag = (safeRate / 70.0).toInt().coerceAtMost(frameSize - 2) // 70 Hz min

            // First pass: estimate frame RMS distribution for adaptive VAD threshold
            val frameRmsList = mutableListOf<Double>()
            var pos = 0
            while (pos + frameSize <= audioSamples.size) {
                var sumSq = 0.0
                for (i in 0 until frameSize) {
                    val s = audioSamples[pos + i].toDouble()
                    sumSq += s * s
                }
                frameRmsList.add(sqrt(sumSq / frameSize))
                pos += hopSize
            }

            val sortedRms = frameRmsList.sorted()
            val p90Rms = if (sortedRms.isNotEmpty()) sortedRms[(sortedRms.size * 0.90).toInt().coerceAtMost(sortedRms.lastIndex)] else 0.0
            val vadThreshold = maxOf(350.0, p90Rms * 0.25)

            data class VoicedFrame(val frameIndex: Int, val periodSec: Double, val rms: Double)
            val voicedFrames = mutableListOf<VoicedFrame>()

            for ((fIdx, frameRms) in frameRmsList.withIndex()) {
                if (frameRms < vadThreshold) continue // skip silence / background noise

                val start = fIdx * hopSize
                var bestLag = -1
                var bestNac = -1.0
                val nacs = DoubleArray(maxLag + 1)

                for (lag in minLag..maxLag) {
                    var corr = 0.0
                    var e1 = 0.0
                    var e2 = 0.0
                    val limit = frameSize - lag
                    for (i in 0 until limit) {
                        val a = audioSamples[start + i].toDouble()
                        val b = audioSamples[start + i + lag].toDouble()
                        corr += a * b
                        e1 += a * a
                        e2 += b * b
                    }
                    val nac = corr / (sqrt(e1 * e2) + 1e-12)
                    nacs[lag] = nac
                    if (nac > bestNac) {
                        bestNac = nac
                        bestLag = lag
                    }
                }

                // Require periodicity >= 0.60 to exclude breath noise/unvoiced fricatives (HNR proxy)
                if (bestLag in (minLag + 1) until maxLag && bestNac >= 0.60) {
                    val prev = nacs[bestLag - 1]
                    val curr = nacs[bestLag]
                    val next = nacs[bestLag + 1]
                    val denom = prev - 2.0 * curr + next
                    val delta = if (abs(denom) > 1e-9) (0.5 * (prev - next) / denom).coerceIn(-0.5, 0.5) else 0.0
                    val refinedLag = bestLag + delta
                    voicedFrames.add(VoicedFrame(fIdx, refinedLag / safeRate, frameRms))
                }
            }

            voicedFrameCount = voicedFrames.size
            if (voicedFrames.size >= 8) {
                var jitterSum = 0.0
                var jitterPairs = 0
                var shimmerSum = 0.0
                var shimmerPairs = 0
                var periodSum = 0.0
                var ampSum = 0.0

                for (vf in voicedFrames) {
                    periodSum += vf.periodSec
                    ampSum += vf.rms
                }
                val meanPeriod = periodSum / voicedFrames.size
                val meanAmp = ampSum / voicedFrames.size

                for (i in 0 until voicedFrames.size - 1) {
                    val a = voicedFrames[i]
                    val b = voicedFrames[i + 1]
                    // Only compare truly contiguous voiced frames and skip sharp pitch/octave jumps
                    if (b.frameIndex == a.frameIndex + 1) {
                        val relJump = abs(b.periodSec - a.periodSec) / maxOf(a.periodSec, 1e-6)
                        if (relJump < 0.20) {
                            jitterSum += abs(b.periodSec - a.periodSec)
                            jitterPairs++
                            shimmerSum += abs(b.rms - a.rms)
                            shimmerPairs++
                        }
                    }
                }

                if (jitterPairs >= 6 && meanPeriod > 0.0 && meanAmp > 0.0) {
                    jitter = (jitterSum / jitterPairs) / meanPeriod
                    shimmer = (shimmerSum / shimmerPairs) / meanAmp
                    isFatiguedByAudio = jitter > 0.025 || shimmer > 0.075
                }
            }
        }

        // 3. Merge STT + Acoustic findings
        val combinedSymptoms = mutableListOf<String>()
        val combinedDeficient = mutableListOf<NutrientDetail>()
        val combinedSufficient = mutableListOf<SufficientNutrientDetail>()

        if (symptomResult != null) {
            combinedSymptoms.addAll(symptomResult.detectedSymptoms)
            combinedDeficient.addAll(symptomResult.deficientNutrients)
            combinedSufficient.addAll(symptomResult.sufficientNutrients)
        }

        if (isFatiguedByAudio) {
            combinedSymptoms.add(
                "음성 주파수 흔들림 (Jitter ${String.format(Locale.US, "%.2f", jitter * 100)}%, Shimmer ${String.format(Locale.US, "%.2f", shimmer * 100)}%)"
            )
            val containsVitB = combinedDeficient.any { it.name.contains("비타민 B") }
            if (!containsVitB) {
                combinedDeficient.add(
                    NutrientDetail(
                        name = "비타민 B12",
                        severity = "Moderate",
                        symptomExplanation = "발성 주기·진폭 미세 변동이 높아 신경 피로 또는 비타민 B군 점검이 도움이 될 수 있습니다.",
                        recommendedFoods = listOf("육류", "조개류", "연어", "우유")
                    )
                )
            }
        }

        if (combinedSymptoms.isEmpty()) {
            val noVoiceMsg = if (audioSamples != null && voicedFrameCount < 8 && recognizedText.isBlank()) {
                "유효 발성 구간이 부족합니다 ('아~' 소리를 일정하게 3초 이상 내어 재측정해 주세요)"
            } else {
                "안정적인 음성 톤 및 양호한 상태"
            }
            combinedSymptoms.add(noVoiceMsg)
        }

        if (combinedDeficient.isEmpty() && combinedSufficient.isEmpty() && (recognizedText.isNotBlank() || voicedFrameCount >= 8)) {
            combinedSufficient.add(
                SufficientNutrientDetail(
                    name = "비타민 B군 & 필수 미네랄",
                    symptomExplanation = "발성 안정도 및 텍스트 증상 분석 결과 특이 결핍 신호가 관찰되지 않았습니다.",
                    role = "신경 수초 보호 및 정상 에너지 대사"
                )
            )
        }

        val adviceText = buildString {
            if (recognizedText.isNotBlank()) {
                append("인식된 음성: \"$recognizedText\"\n")
            }
            when {
                symptomResult != null -> append(symptomResult.advice)
                isFatiguedByAudio -> append("지속 발성 구간(유성음 $voicedFrameCount 프레임)에서 성대 미세 변동이 감지되어 신경계 보효소인 비타민 B군 섭취와 휴식을 추천합니다.")
                audioSamples != null && voicedFrameCount < 8 -> append("조용한 환경에서 '아~' 소리를 3초 이상 일정하게 녹음하면 보다 정확한 피로도 분석이 가능합니다.")
                else -> append("발성 피치 안정성 및 증상 파싱 결과 특이 소견이 발견되지 않았습니다.")
            }
        }

        return NailAnalysisResult(
            id = mockId,
            date = dateStr,
            imagePath = imagePath,
            symptoms = combinedSymptoms,
            deficientNutrients = combinedDeficient,
            sufficientNutrients = combinedSufficient,
            overallAdvice = adviceText
        )
    }
}
