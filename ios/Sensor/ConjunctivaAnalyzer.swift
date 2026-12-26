import Foundation
import UIKit

class ConjunctivaAnalyzer {
    static let roiXMin: CGFloat = 0.15
    static let roiXMax: CGFloat = 0.85
    static let roiYMin: CGFloat = 0.55
    static let roiYMax: CGFloat = 0.72

    static func analyze(image: UIImage, imagePath: String) -> NailAnalysisResult {
        guard let cgImage = image.cgImage, cgImage.width > 0, cgImage.height > 0 else {
            return retryResult(imagePath: imagePath, symptoms: ["결막 미감지"], advice: "유효하지 않은 이미지입니다. 다시 촬영해 주세요.")
        }

        let width = min(320, cgImage.width)
        let height = min(320, cgImage.height)
        var pixelData = [UInt8](repeating: 0, count: width * height * 4)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(
            data: &pixelData, width: width, height: height, bitsPerComponent: 8,
            bytesPerRow: width * 4, space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        ) else {
            return retryResult(imagePath: imagePath, symptoms: ["결막 미감지"], advice: "이미지 버퍼 생성에 실패했습니다.")
        }
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        var lumaSum = 0.0; var lumaCount = 0
        for y in stride(from: 0, to: height, by: 4) {
            for x in stride(from: 0, to: width, by: 4) {
                let off = (y * width + x) * 4
                lumaSum += 0.299 * Double(pixelData[off]) + 0.587 * Double(pixelData[off + 1]) + 0.114 * Double(pixelData[off + 2])
                lumaCount += 1
            }
        }
        let avgLuma = lumaCount > 0 ? lumaSum / Double(lumaCount) : 0.0
        guard avgLuma >= 40.0 && avgLuma <= 220.0 else {
            return retryResult(imagePath: imagePath, symptoms: ["조도 부적합"], advice: "촬영 환경의 조도가 너무 어둡거나 밝습니다. 적절한 조도에서 다시 촬영해 주세요.")
        }

        // Clamped sclera white balance
        var sclR = 0.0; var sclG = 0.0; var sclB = 0.0; var sclCount = 0
        for y in Int(Double(height) * 0.15)...Int(Double(height) * 0.52) {
            for x in Int(Double(width) * 0.15)...Int(Double(width) * 0.85) {
                let off = (y * width + x) * 4
                let r = Double(pixelData[off]); let g = Double(pixelData[off + 1]); let b = Double(pixelData[off + 2])
                let maxC = max(r, max(g, b)); let minC = min(r, min(g, b))
                let s = maxC > 0 ? (maxC - minC) / maxC : 0.0
                let v = maxC / 255.0
                if s < 0.10 && v >= 0.72 && v <= 0.96 && abs(r - g) < 18 && abs(g - b) < 18 {
                    sclR += r; sclG += g; sclB += b; sclCount += 1
                }
            }
        }
        let scaleR: Double; let scaleG: Double; let scaleB: Double
        if sclCount > 50 {
            let mR = sclR / Double(sclCount); let mG = sclG / Double(sclCount); let mB = sclB / Double(sclCount)
            let target = max(180.0, min(240.0, (mR + mG + mB) / 3.0))
            scaleR = max(0.75, min(1.35, target / mR))
            scaleG = max(0.75, min(1.35, target / mG))
            scaleB = max(0.75, min(1.35, target / mB))
        } else {
            scaleR = 1.0; scaleG = 1.0; scaleB = 1.0
        }

        let x0 = Int(CGFloat(width) * roiXMin); let x1 = min(width - 1, Int(CGFloat(width) * roiXMax))
        let y0 = Int(CGFloat(height) * roiYMin); let y1 = min(height - 1, Int(CGFloat(height) * roiYMax))
        var totalRI = 0.0; var totalNRI = 0.0; var count = 0

        for y in y0...y1 {
            for x in x0...x1 {
                let off = (y * width + x) * 4
                let r = min(255.0, Double(pixelData[off]) * scaleR)
                let g = min(255.0, Double(pixelData[off + 1]) * scaleG)
                let b = min(255.0, Double(pixelData[off + 2]) * scaleB)
                let maxC = max(r, max(g, b)); let minC = min(r, min(g, b))
                let v = maxC / 255.0
                if v < 0.22 || v > 0.92 { continue }
                let delta = maxC - minC
                let s = maxC > 0 ? delta / maxC : 0.0
                var h = 0.0
                if delta > 0 {
                    if maxC == r { h = ((g - b) / delta + 6.0).truncatingRemainder(dividingBy: 6.0) * 60.0 }
                    else if maxC == g { h = ((b - r) / delta + 2.0) * 60.0 }
                    else { h = ((r - g) / delta + 4.0) * 60.0 }
                }
                if !((h <= 45.0 || h >= 315.0) || s < 0.18) { continue }
                let sumRGB = r + g + b + 1.0
                totalRI += (r - b) / sumRGB
                totalNRI += r / sumRGB
                count += 1
            }
        }

        guard count >= 50 else {
            return retryResult(imagePath: imagePath, symptoms: ["결막 미감지"], advice: "유효한 결막 영역이 감지되지 않았습니다. 다시 촬영해 주세요.")
        }

        let avgRI = totalRI / Double(count)
        let avgNRI = totalNRI / Double(count)
        let isAnemic = avgRI < 0.04
        let isPallor = avgRI < 0.065 && avgNRI < 0.38
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())

        if isAnemic || isPallor {
            let sev = isAnemic ? "Severe" : "Moderate"
            let riStr = String(format: "%.3f", avgRI)
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["안구 결막 창백 (헤모글로빈 부족 의심, RI: \(riStr))"],
                deficientNutrients: [
                    NutrientDetail(name: "철분", status: "결핍 의심", severity: sev, description: "결막 혈색 지수(RI: \(riStr))가 기준치를 하회했습니다.", foods: ["붉은 살코기", "시금치", "조개류", "건포도"])
                ],
                sufficientNutrients: [],
                overallAdvice: "결막 혈색이 창백하게 측정되었습니다. 자연광에서 재촬영하고 증상 지속 시 혈액검사를 권장합니다.",
                symptomRegions: []
            )
        } else {
            return NailAnalysisResult(
                id: UUID().uuidString, date: dateStr, imagePath: imagePath,
                symptoms: ["특이사항 없음 (결막 상태 양호)"],
                deficientNutrients: [],
                sufficientNutrients: [
                    SufficientNutrientDetail(name: "철분", description: "결막 혈색 지수(Redness Index)가 정상 범위입니다.")
                ],
                overallAdvice: "안구 결막 색상 지수가 정상 범위 내에 있습니다.",
                symptomRegions: []
            )
        }
    }

    private static func retryResult(imagePath: String, symptoms: [String], advice: String) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return NailAnalysisResult(
            id: UUID().uuidString, date: formatter.string(from: Date()), imagePath: imagePath,
            symptoms: symptoms, deficientNutrients: [], sufficientNutrients: [],
            overallAdvice: advice, symptomRegions: []
        )
    }
}
