import Foundation
import UIKit

class KitReader {
    static func readKit(image: UIImage, imagePath: String) -> NailAnalysisResult {
        guard let cgImage = image.cgImage, cgImage.width > 10, cgImage.height > 10 else {
            return invalidResult(imagePath: imagePath, symptom: "키트 미감지", advice: "유효한 키트 이미지가 아닙니다.")
        }

        let width = min(400, cgImage.width)
        let height = min(200, cgImage.height)
        var pixelData = [UInt8](repeating: 0, count: width * height * 4)
        guard let ctx = CGContext(
            data: &pixelData, width: width, height: height, bitsPerComponent: 8,
            bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        ) else {
            return invalidResult(imagePath: imagePath, symptom: "키트 미감지", advice: "이미지 처리에 실패했습니다.")
        }
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        let startX = Int(Double(width) * 0.25)
        let endX = min(width - 1, Int(Double(width) * 0.85))
        let halfBand = max(0, min(3, height / 60))
        var bestProfile: [Double]? = nil
        var bestStd = -1.0

        for ratio in [0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65] {
            let cy = Int(Double(height) * ratio)
            let y0 = max(0, cy - halfBand)
            let y1 = min(height - 1, cy + halfBand)
            let rows = Double(y1 - y0 + 1)
            var profile = [Double](repeating: 0.0, count: width)
            for y in y0...y1 {
                for x in 0..<width {
                    let off = (y * width + x) * 4
                    // Green-weighted intensity boosts red/pink colloidal gold test lines
                    profile[x] += 0.20 * Double(pixelData[off]) + 0.60 * Double(pixelData[off + 1]) + 0.20 * Double(pixelData[off + 2])
                }
            }
            for x in 0..<width { profile[x] /= rows }
            let slice = profile[startX...endX]
            let mean = slice.reduce(0.0, +) / Double(slice.count)
            let std = sqrt(slice.reduce(0.0) { $0 + ($1 - mean) * ($1 - mean) } / Double(slice.count))
            if std > bestStd { bestStd = std; bestProfile = profile }
        }

        guard let intensities = bestProfile, bestStd >= 8.0 else {
            return invalidResult(imagePath: imagePath, symptom: "키트 미감지", advice: "진단 키트를 감지하지 못했습니다.")
        }

        let sortedBg = intensities[startX...endX].sorted()
        let bg = sortedBg[min(sortedBg.count - 1, Int(Double(sortedBg.count) * 0.85))]
        let cSlice = intensities[Int(Double(width) * 0.30)...Int(Double(width) * 0.50)]
        let tSlice = intensities[Int(Double(width) * 0.51)...Int(Double(width) * 0.80)]
        let cDip = max(0.0, bg - (cSlice.min() ?? bg))
        let tDip = max(0.0, bg - (tSlice.min() ?? bg))

        guard cDip >= max(18.0, bg * 0.12) else {
            return invalidResult(imagePath: imagePath, symptom: "유효하지 않은 키트 (대조선 C 미감지)", advice: "대조선(C 라인)이 확인되지 않아 판독할 수 없습니다.")
        }

        let ratio = min(2.5, tDip / cDip)
        let vitDLevel = max(4.0, min(92.0, ratio * 45.0))
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())
        let levelStr = String(format: "%.1f", vitDLevel)

        if vitDLevel < 30.0 {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["비타민 D 결핍 수치 감지 (\(levelStr) ng/mL)"],
                deficientNutrients: [
                    NutrientDetail(name: "비타민 D", status: "결핍 의심", severity: "Moderate", description: "발색 비율(T/C) 추정 농도가 \(levelStr) ng/mL입니다. (※ 로트별 보정곡선 미적용 참고치)", foods: ["등푸른 생선", "표고버섯", "달걀노른자", "연어"])
                ],
                sufficientNutrients: [],
                overallAdvice: "LFA 판독 결과 비타민 D가 \(levelStr) ng/mL로 결핍 의심 수준입니다. 정확한 수치는 혈액검사로 확인하세요.",
                symptomRegions: []
            )
        } else {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["비타민 D 농도 양호 (\(levelStr) ng/mL)"],
                deficientNutrients: [],
                sufficientNutrients: [
                    SufficientNutrientDetail(name: "비타민 D", description: "발색 비율(T/C) 추정치가 \(levelStr) ng/mL로 정상 범위입니다.")
                ],
                overallAdvice: "LFA 스트립 판독 결과 비타민 D 추정 지수가 양호합니다.",
                symptomRegions: []
            )
        }
    }

    private static func invalidResult(imagePath: String, symptom: String, advice: String) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return NailAnalysisResult(
            id: UUID().uuidString, date: formatter.string(from: Date()), imagePath: imagePath,
            symptoms: [symptom], deficientNutrients: [], sufficientNutrients: [],
            overallAdvice: advice, symptomRegions: []
        )
    }
}
