import Foundation

class VoiceAnalyzer {
    static func analyzeVoice(audioSamples: [Int16], imagePath: String, sampleRate: Int = 16000) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())
        let safeRate = max(4000, min(48000, sampleRate))

        guard audioSamples.count >= safeRate / 4 else {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["유효 발성 구간 부족 ('아~' 소리를 3초 이상 내어 재측정해 주세요)"],
                deficientNutrients: [], sufficientNutrients: [],
                overallAdvice: "음성 데이터가 부족합니다. 조용한 환경에서 다시 녹음해 주세요.",
                symptomRegions: []
            )
        }

        let frameSize = max(256, min(1024, Int(Double(safeRate) * 0.032)))
        let hop = frameSize / 2
        let minLag = max(8, Int(Double(safeRate) / 400.0))
        let maxLag = min(frameSize - 2, Int(Double(safeRate) / 70.0))

        var rmsList: [Double] = []
        var pos = 0
        while pos + frameSize <= audioSamples.count {
            var sumSq = 0.0
            for i in 0..<frameSize { sumSq += Double(audioSamples[pos + i]) * Double(audioSamples[pos + i]) }
            rmsList.append(sqrt(sumSq / Double(frameSize)))
            pos += hop
        }
        let sortedRms = rmsList.sorted()
        let p90 = sortedRms.isEmpty ? 0.0 : sortedRms[min(sortedRms.count - 1, Int(Double(sortedRms.count) * 0.90))]
        let vad = max(350.0, p90 * 0.25)

        var voiced: [(idx: Int, period: Double, rms: Double)] = []
        for (fIdx, rms) in rmsList.enumerated() where rms >= vad {
            let start = fIdx * hop
            var bestLag = -1; var bestNac = -1.0
            var nacs = [Double](repeating: 0.0, count: maxLag + 1)
            for lag in minLag...maxLag {
                var corr = 0.0; var e1 = 0.0; var e2 = 0.0
                for i in 0..<(frameSize - lag) {
                    let a = Double(audioSamples[start + i])
                    let b = Double(audioSamples[start + i + lag])
                    corr += a * b; e1 += a * a; e2 += b * b
                }
                let nac = corr / (sqrt(e1 * e2) + 1e-12)
                nacs[lag] = nac
                if nac > bestNac { bestNac = nac; bestLag = lag }
            }
            if bestLag > minLag && bestLag < maxLag && bestNac >= 0.55 {
                let d = nacs[bestLag - 1] - 2.0 * nacs[bestLag] + nacs[bestLag + 1]
                let delta = abs(d) > 1e-9 ? max(-0.5, min(0.5, 0.5 * (nacs[bestLag - 1] - nacs[bestLag + 1]) / d)) : 0.0
                voiced.append((fIdx, (Double(bestLag) + delta) / Double(safeRate), rms))
            }
        }

        guard voiced.count >= 8 else {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["유효 발성 구간 부족 (재측정 필요)"],
                deficientNutrients: [], sufficientNutrients: [],
                overallAdvice: "명확한 발성(유성음) 구간이 부족합니다. '아~' 소리를 일정하게 3초 이상 녹음해 주세요.",
                symptomRegions: []
            )
        }

        let meanP = voiced.reduce(0.0) { $0 + $1.period } / Double(voiced.count)
        let meanA = voiced.reduce(0.0) { $0 + $1.rms } / Double(voiced.count)
        var jSum = 0.0; var sSum = 0.0; var pairs = 0
        for i in 0..<(voiced.count - 1) where voiced[i + 1].idx == voiced[i].idx + 1 {
            if abs(voiced[i + 1].period - voiced[i].period) / max(1e-6, voiced[i].period) < 0.20 {
                jSum += abs(voiced[i + 1].period - voiced[i].period)
                sSum += abs(voiced[i + 1].rms - voiced[i].rms)
                pairs += 1
            }
        }
        let jitter = (pairs >= 6 && meanP > 0) ? (jSum / Double(pairs)) / meanP : 0.0
        let shimmer = (pairs >= 6 && meanA > 0) ? (sSum / Double(pairs)) / meanA : 0.0
        let isFatigued = jitter > 0.025 || shimmer > 0.075

        if isFatigued {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["음성 주파수 흔들림 (Jitter \(String(format: "%.2f", jitter * 100))%, Shimmer \(String(format: "%.2f", shimmer * 100))%)"],
                deficientNutrients: [
                    NutrientDetail(name: "비타민 B12", status: "점검 권장", severity: "Moderate", description: "발성 주기/진폭 변동이 높아 신경 피로 점검이 도움이 될 수 있습니다.", foods: ["육류", "조개류", "연어", "우유"])
                ],
                sufficientNutrients: [],
                overallAdvice: "발성 미세 변동이 감지되었습니다. 휴식과 함께 비타민 B군 섭취를 권장합니다.",
                symptomRegions: []
            )
        }
        return NailAnalysisResult(
            id: UUID().uuidString, date: dateStr, imagePath: imagePath,
            symptoms: ["안정적인 목소리 톤 (안정도 양호)"],
            deficientNutrients: [],
            sufficientNutrients: [SufficientNutrientDetail(name: "비타민 B군", description: "Jitter/Shimmer가 안정적 범위입니다.")],
            overallAdvice: "성대 발성 안정성이 양호합니다.",
            symptomRegions: []
        )
    }
}
