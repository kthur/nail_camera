import Foundation

class SleepAudioAnalyzer {
    static let defaultSampleRate = 16000

    static func analyzeAudioBuffer(audioSamples: [Int16], imagePath: String, sampleRate: Int = defaultSampleRate) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())
        let frameSize = 512

        guard audioSamples.count >= frameSize else {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["분석 샘플 부족 (재측정 필요)"],
                deficientNutrients: [], sufficientNutrients: [],
                overallAdvice: "수면 음향 데이터가 부족합니다. 마이크 녹음 데이터를 수집한 뒤 다시 측정해 주세요.",
                symptomRegions: []
            )
        }

        let safeRate = Double(max(1000, sampleRate))
        let rmsAll = sqrt(audioSamples.reduce(0.0) { $0 + Double($1) * Double($1) } / Double(audioSamples.count))
        let overallDb = max(10.0, min(100.0, 20.0 * log10(rmsAll + 1e-5)))

        let hop = frameSize / 2
        let binLow = max(1, Int(80.0 * Double(frameSize) / safeRate))
        let binHigh = min(frameSize / 2 - 1, Int(500.0 * Double(frameSize) / safeRate))
        var snoreEnergy = 0.0; var totalEnergy = 0.0
        var silentFrames = 0; var totalFrames = 0

        var start = 0
        while start + frameSize <= audioSamples.count {
            var frameSumSq = 0.0
            for i in 0..<frameSize {
                let s = Double(audioSamples[start + i])
                frameSumSq += s * s
            }
            let frameDb = max(0.0, min(100.0, 20.0 * log10(sqrt(frameSumSq / Double(frameSize)) + 1e-5)))
            if frameDb < 28.0 { silentFrames += 1 }
            totalFrames += 1

            for k in 1..<(frameSize / 2) {
                var re = 0.0; var im = 0.0
                let base = 2.0 * .pi * Double(k) / Double(frameSize)
                for n in 0..<frameSize {
                    let w = 0.5 * (1.0 - cos(2.0 * .pi * Double(n) / Double(frameSize - 1)))
                    let s = Double(audioSamples[start + n]) * w
                    re += s * cos(base * Double(n))
                    im -= s * sin(base * Double(n))
                }
                let mag2 = re * re + im * im
                totalEnergy += mag2
                if k >= binLow && k <= binHigh { snoreEnergy += mag2 }
            }
            start += hop
        }

        let sber = totalEnergy > 0 ? snoreEnergy / totalEnergy : 0.0
        let silenceRatio = totalFrames > 0 ? Double(silentFrames) / Double(totalFrames) : 0.0
        let isSnoring = sber > 0.35 && overallDb > 42.0
        let hasApnea = isSnoring && silenceRatio > 0.30 && overallDb > 35.0
        let snorePct = String(format: "%.1f", sber * 100.0)
        let dbStr = String(format: "%.1f", overallDb)

        if isSnoring {
            var defs = [NutrientDetail(name: "비타민 D", status: "보충 권장", severity: hasApnea ? "Moderate" : "Mild", description: "코골이 주파수(80–500Hz) 에너지 점유율이 \(snorePct)%입니다.", foods: ["연어", "고등어", "달걀노른자", "버섯"])]
            if hasApnea {
                defs.append(NutrientDetail(name: "마그네슘", status: "보충 권장", severity: "Moderate", description: "정적 구간 비율(\(String(format: "%.1f", silenceRatio * 100.0))%)이 높습니다.", foods: ["아몬드", "귀리", "바나나"]))
            }
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: [hasApnea ? "수면 무호흡 위험 감지 (코골이 \(snorePct)%, \(dbStr) dB)" : "코골이 감지 (\(snorePct)%, \(dbStr) dB)"],
                deficientNutrients: defs, sufficientNutrients: [],
                overallAdvice: "수면 음향 분석에서 코골이 대역 에너지 비율이 \(snorePct)%로 감지되었습니다.",
                symptomRegions: []
            )
        }

        return NailAnalysisResult(
            id: UUID().uuidString, date: dateStr, imagePath: imagePath,
            symptoms: ["안정적인 호흡음 (코골이 점유율 \(snorePct)%, \(dbStr) dB)"],
            deficientNutrients: [],
            sufficientNutrients: [SufficientNutrientDetail(name: "비타민 D & 마그네슘", description: "코골이 주파수 점유율이 낮고 호흡 패턴이 안정적입니다.")],
            overallAdvice: "호흡 음향 모니터링 결과가 양호합니다.",
            symptomRegions: []
        )
    }
}
