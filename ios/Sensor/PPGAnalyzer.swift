import Foundation

class PPGAnalyzer {
    struct PPGMetrics {
        let bpm: Int
        let sdnn: Double
        let stressLevel: Int
        let isMineralDeficient: Bool
    }

    class BandpassFilter {
        private var x1 = 0.0; private var x2 = 0.0
        private var y1 = 0.0; private var y2 = 0.0
        private let b0: Double
        private let b1: Double
        private let b2: Double
        private let a1: Double
        private let a2: Double

        init(sampleRateFps: Double = 30.0) {
            // Simple dynamic 2nd-order bandpass around 0.65–3.5 Hz
            let bw = 2.85 / max(10.0, sampleRateFps)
            let alpha = sin(2.0 * .pi * 1.5 / max(10.0, sampleRateFps)) * sinh(log(2.0) / 2.0 * bw)
            let norm = 1.0 + alpha
            self.b0 = alpha / norm
            self.b1 = 0.0
            self.b2 = -alpha / norm
            self.a1 = (-2.0 * cos(2.0 * .pi * 1.5 / max(10.0, sampleRateFps))) / norm
            self.a2 = (1.0 - alpha) / norm
        }

        func process(sample: Double) -> Double {
            let output = b0 * sample + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = sample
            y2 = y1; y1 = output
            return output
        }
    }

    static func analyzePPG(redMeanBuffer: [Double], timeStamps: [Int64], imagePath: String) -> NailAnalysisResult {
        let size = min(redMeanBuffer.count, timeStamps.count)
        guard size >= 120 else {
            return buildInsufficientResult(imagePath: imagePath, message: "측정 데이터가 부족합니다 (\(size) 프레임). 15초 이상 손가락을 밀착해 다시 측정해 주세요.")
        }

        let durationMs = Double(timeStamps[size - 1] - timeStamps[0])
        let fps = durationMs > 0 ? max(10.0, min(120.0, Double(size - 1) * 1000.0 / durationMs)) : 30.0
        let mean = redMeanBuffer.prefix(size).reduce(0.0, +) / Double(size)
        let bpFilter = BandpassFilter(sampleRateFps: fps)
        let filtered = redMeanBuffer.prefix(size).map { bpFilter.process(sample: $0 - mean) }

        let absSorted = filtered.map { abs($0) }.sorted()
        let threshold = max(1e-4, absSorted[Int(Double(size) * 0.60)])

        // Normalized autocorrelation for refractory window & SQI
        let minLag = max(3, Int(fps * 60.0 / 180.0))
        let maxLag = min(size / 2, Int(fps * 60.0 / 40.0))
        var bestLag = max(minLag, Int(fps * 60.0 / 75.0))
        var bestCorr = -Double.greatestFiniteMagnitude
        if minLag <= maxLag {
            for lag in minLag...maxLag {
                var corr = 0.0; var e1 = 0.0; var e2 = 0.0
                for i in 0..<(size - lag) {
                    corr += filtered[i] * filtered[i + lag]
                    e1 += filtered[i] * filtered[i]
                    e2 += filtered[i + lag] * filtered[i + lag]
                }
                let norm = corr / (sqrt(e1 * e2) + 1e-12)
                if norm > bestCorr { bestCorr = norm; bestLag = lag }
            }
        }
        guard bestCorr >= 0.25 else {
            return buildInsufficientResult(imagePath: imagePath, message: "신호 품질이 낮아 분석할 수 없습니다. 손가락을 움직이지 말고 다시 측정해 주세요.")
        }

        let refractory = max(minLag, Int(Double(bestLag) * 0.60))
        var peakTimesMs: [Double] = []
        var lastIdx = -refractory
        for i in 2..<(size - 2) {
            let v = filtered[i]
            if v >= threshold && v > filtered[i - 1] && v > filtered[i - 2] && v > filtered[i + 1] && v > filtered[i + 2] {
                if (i - lastIdx) >= refractory {
                    let denom = filtered[i - 1] - 2.0 * v + filtered[i + 1]
                    let delta = abs(denom) > 1e-9 ? max(-0.5, min(0.5, 0.5 * (filtered[i - 1] - filtered[i + 1]) / denom)) : 0.0
                    let refinedIdx = Double(i) + delta
                    let i0 = max(0, min(size - 2, Int(refinedIdx)))
                    let frac = refinedIdx - Double(i0)
                    let tMs = Double(timeStamps[i0]) + frac * Double(timeStamps[i0 + 1] - timeStamps[i0])
                    peakTimesMs.append(tMs)
                    lastIdx = i
                }
            }
        }

        var rrIntervals: [Double] = []
        if peakTimesMs.count >= 2 {
            for k in 0..<(peakTimesMs.count - 1) {
                let rr = peakTimesMs[k + 1] - peakTimesMs[k]
                if rr >= 333.0 && rr <= 1500.0 { rrIntervals.append(rr) }
            }
        }
        guard rrIntervals.count >= 4 else {
            return buildInsufficientResult(imagePath: imagePath, message: "심박 피크가 부족합니다. 다시 측정해 주세요.")
        }

        let medianRR = rrIntervals.sorted()[rrIntervals.count / 2]
        let cleanRR = rrIntervals.filter { abs($0 - medianRR) / medianRR <= 0.30 }
        guard cleanRR.count >= 4 else {
            return buildInsufficientResult(imagePath: imagePath, message: "심박 변동 잡음이 커 재측정이 필요합니다.")
        }

        let avgRRI = cleanRR.reduce(0.0, +) / Double(cleanRR.count)
        let bpm = max(40, min(180, Int(60000.0 / avgRRI)))
        let variance = cleanRR.reduce(0.0) { $0 + ($1 - avgRRI) * ($1 - avgRRI) } / Double(cleanRR.count - 1)
        let sdnn = sqrt(variance)
        let stressLevel = max(10, min(95, Int((110.0 - sdnn) * 1.1)))
        let isMineralDeficient = sdnn < 32.0

        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())

        if isMineralDeficient {
            return NailAnalysisResult(
                id: UUID().uuidString,
                date: dateStr,
                imagePath: imagePath,
                symptoms: ["자율신경 긴장 (마그네슘/칼슘 점검 권장)", "BPM: \(bpm), HRV(SDNN): \(String(format: "%.1f", sdnn))ms"],
                deficientNutrients: [
                    NutrientDetail(name: "마그네슘", status: "보충 권장", severity: "Moderate", description: "심박 변이도(HRV)가 낮아 스트레스 완화용 마그네슘 점검이 권장됩니다.", foods: ["귀리", "아몬드", "바나나", "호박씨"]),
                    NutrientDetail(name: "칼슘", status: "보조 점검", severity: "Moderate", description: "심근·신경 이완 조절에 관여하는 칼슘 균형 점검이 도움이 될 수 있습니다.", foods: ["우유", "치즈", "멸치", "두부"])
                ],
                sufficientNutrients: [],
                overallAdvice: "PPG 혈류 분석 결과 BPM \(bpm), SDNN \(String(format: "%.1f", sdnn))ms, 스트레스 지수 \(stressLevel)로 긴장 상태가 감지되었습니다.",
                symptomRegions: []
            )
        } else {
            return NailAnalysisResult(
                id: UUID().uuidString,
                date: dateStr,
                imagePath: imagePath,
                symptoms: ["BPM: \(bpm), HRV: \(String(format: "%.1f", sdnn))ms (정상)"],
                deficientNutrients: [],
                sufficientNutrients: [
                    SufficientNutrientDetail(name: "마그네슘 & 칼슘", description: "심박 변이가 안정적이며 자율신경계 긴장도가 양호합니다.")
                ],
                overallAdvice: "광혈류(PPG) 분석 결과 맥박과 SDNN(\(String(format: "%.1f", sdnn))ms)이 정상 범위입니다.",
                symptomRegions: []
            )
        }
    }

    private static func buildInsufficientResult(imagePath: String, message: String) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return NailAnalysisResult(
            id: UUID().uuidString,
            date: formatter.string(from: Date()),
            imagePath: imagePath,
            symptoms: ["신호 품질 부족 (재측정 필요)"],
            deficientNutrients: [],
            sufficientNutrients: [],
            overallAdvice: message,
            symptomRegions: []
        )
    }
}
