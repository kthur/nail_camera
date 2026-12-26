import UIKit
import CoreGraphics

struct NailFeatureExtractor {

    static func extract(image: UIImage) -> NailFeatures {
        guard let cgImage = image.cgImage else {
            return NailFeatures(
                averageRedness: 0, averageSaturation: 0, averageBrightness: 0,
                whiteSpotRatio: 0, darkEdgeRatio: 0, brightnessStdDev: 0, rednessUniformity: 0,
                isPale: false, hasWhiteSpots: false, isDarkEdges: false, isUnevenTexture: false, isLowRedness: false
            )
        }

        let width = 150
        let height = 200
        let totalPixels = width * height

        let colorSpace = CGColorSpaceCreateDeviceRGB()
        var pixelData = [UInt8](repeating: 0, count: totalPixels * 4)

        guard let context = CGContext(
            data: &pixelData,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        ) else {
            return NailFeatures(
                averageRedness: 0, averageSaturation: 0, averageBrightness: 0,
                whiteSpotRatio: 0, darkEdgeRatio: 0, brightnessStdDev: 0, rednessUniformity: 0,
                isPale: false, hasWhiteSpots: false, isDarkEdges: false, isUnevenTexture: false, isLowRedness: false
            )
        }

        // Aspect-preserving center crop matching Android (0.50w x 1.50*0.50w)
        let srcW = CGFloat(cgImage.width)
        let srcH = CGFloat(cgImage.height)
        let cropW = srcW * 0.50
        let cropH = min(srcH, cropW * 1.50)
        let cropRect = CGRect(x: (srcW - cropW) / 2.0, y: (srcH - cropH) / 2.0, width: cropW, height: cropH)
        let drawImage = cgImage.cropping(to: cropRect) ?? cgImage
        context.draw(drawImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        var vGrid = [Double](repeating: 0.0, count: totalPixels)
        var rGrid = [Double](repeating: 0.0, count: totalPixels)
        var sSum = 0.0
        var rSum = 0.0
        var bSum = 0.0
        var vSum = 0.0

        var whiteSpotPixelCount = 0
        var darkEdgePixelCount = 0
        var allV: [Double] = []
        allV.reserveCapacity(totalPixels)

        for y in 0..<height {
            for x in 0..<width {
                let idx = y * width + x
                let offset = idx * 4
                let r = Double(pixelData[offset])
                let g = Double(pixelData[offset + 1])
                let b = Double(pixelData[offset + 2])
                let v = max(r, max(g, b)) / 255.0
                vGrid[idx] = v
                rGrid[idx] = r
                allV.append(v)
                vSum += v
            }
        }

        let sortedV = allV.sorted()
        let medianV = sortedV[sortedV.count / 2]
        let illumNorm = min(max(medianV, 0.15), 0.85)
        let whiteVThreshold = min(max(illumNorm * 1.45, 0.62), 0.90)
        let darkVThreshold = min(max(illumNorm * 0.60, 0.15), 0.40)

        var rSamples: [Double] = []
        var vSamples: [Double] = []
        var validCount = 0

        for y in 0..<height {
            for x in 0..<width {
                let idx = y * width + x
                let offset = idx * 4
                let r = Double(pixelData[offset])
                let g = Double(pixelData[offset + 1])
                let b = Double(pixelData[offset + 2])
                let maxC = max(r, max(g, b))
                let minC = min(r, min(g, b))
                let delta = maxC - minC
                let s = maxC > 0 ? delta / maxC : 0.0
                let v = maxC / 255.0

                rSum += r
                bSum += b
                sSum += s
                rSamples.append(r)
                vSamples.append(v)
                validCount += 1

                // Exclude saturated specular glare (v > 0.96)
                if s < 0.14 && v > whiteVThreshold && v <= 0.96 && v > (vSum / Double(totalPixels)) * 1.15 {
                    whiteSpotPixelCount += 1
                }

                let isNearEdge = (x < 20 || x > 130 || y < 25 || y > 175)
                if isNearEdge && v < darkVThreshold && r < 80 {
                    darkEdgePixelCount += 1
                }
            }
        }

        let countD = Double(max(1, validCount))
        let avgR = rSum / countD
        let avgB = bSum / countD
        let avgS = sSum / countD // Actual mean saturation (fixes skinPixelCount bug)
        let avgV = vSum / Double(totalPixels)

        // Real standard deviations (fixes hardcoded 0.1 / 5.0)
        let brightnessStdDev = sqrt(vSamples.reduce(0.0) { $0 + ($1 - avgV) * ($1 - avgV) } / countD)
        let rednessUniformity = sqrt(rSamples.reduce(0.0) { $0 + ($1 - avgR) * ($1 - avgR) } / countD)

        // Directional gradients (|dV/dx| vs |dV/dy|) to isolate vertical ridges
        var horizVDiffs = 0.0; var horizRDiffs = 0.0; var horizCount = 0
        var vertVDiffs = 0.0; var vertCount = 0
        for y in 1..<(height - 1) {
            for x in 1..<(width - 1) {
                let idx = y * width + x
                if vGrid[idx] > 0.85 && rGrid[idx] > 195.0 { continue }
                horizVDiffs += abs(vGrid[idx] - vGrid[idx + 1])
                horizRDiffs += abs(rGrid[idx] - rGrid[idx + 1])
                horizCount += 1
                vertVDiffs += abs(vGrid[idx] - vGrid[idx + width])
                vertCount += 1
            }
        }
        let avgHorizVGrad = horizCount > 0 ? horizVDiffs / Double(horizCount) : 0.0
        let avgHorizRGrad = horizCount > 0 ? horizRDiffs / Double(horizCount) : 0.0
        let avgVertVGrad = vertCount > 0 ? vertVDiffs / Double(vertCount) : 0.0

        let whiteSpotRatio = Double(whiteSpotPixelCount) / countD
        let darkEdgeRatio = Double(darkEdgePixelCount) / countD
        let rBRatio = avgR / (avgB + 1e-5)

        let isDarkEdges = darkEdgeRatio > 0.08
        let isLowRedness = (avgR < 135.0 || rBRatio < 1.12) && !isDarkEdges && avgV < 0.86
        // Fixes tautology (avgVOverall > avgVOverall * 0.96 was always true!)
        let isPale = avgS < 0.18 && avgV > illumNorm * 0.96 && avgR < 190.0 && avgV < 0.86
        let hasWhiteSpots = whiteSpotRatio >= 0.022 && whiteSpotRatio <= 0.25
        let isUnevenTexture = avgHorizVGrad > 0.025 && avgHorizRGrad > 5.5 && avgHorizVGrad > avgVertVGrad * 1.15

        return NailFeatures(
            averageRedness: avgR,
            averageSaturation: avgS,
            averageBrightness: avgV,
            whiteSpotRatio: whiteSpotRatio,
            darkEdgeRatio: darkEdgeRatio,
            brightnessStdDev: brightnessStdDev,
            rednessUniformity: rednessUniformity,
            isPale: isPale,
            hasWhiteSpots: hasWhiteSpots,
            isDarkEdges: isDarkEdges,
            isUnevenTexture: isUnevenTexture,
            isLowRedness: isLowRedness
        )
    }
}
