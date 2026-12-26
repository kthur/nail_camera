import Foundation
import CoreML
import UIKit

/// Phase E CoreML parity runner matching Android `TFLiteClassifier` + `NailClassifier` behavior:
/// - Reads `model_v3_calibration.json` (temperature, class_biases, recommended_thresholds, ood_max_prob_threshold, resize_mode)
/// - Applies label-preserving TTA (primary, horizontal flip, 84% inner inset zoom; weights [2.0, 1.5, 1.0])
/// - Applies melanoma safety alert floor (never suppressed by OOD or personalization)
/// - Gracefully returns `nil` if the `.mlmodelc` bundle resource is not yet installed so `NailClassifier` falls back to CV.
struct CoreMLCalibration: Codable {
    let temperature: Float?
    let class_biases: [Float]?
    let recommended_thresholds: [String: Float]?
    let ood_max_prob_threshold: Float?
    let resize_mode: String?
}

final class CoreMLNailClassifier {
    static let shared = CoreMLNailClassifier()
    static let melanomaSafetyAlertThreshold: Float = 0.20

    private var model: MLModel?
    private var labels: [String] = []
    private var calibration: CoreMLCalibration?
    private var loadAttempted = false

    private init() {}

    func ensureLoaded(modelName: String = "model_v3", calibrationName: String = "model_v3_calibration") -> Bool {
        if model != nil { return true }
        if loadAttempted { return false }
        loadAttempted = true

        guard let modelURL = Bundle.main.url(forResource: modelName, withExtension: "mlmodelc") else {
            return false
        }
        do {
            let config = MLModelConfiguration()
            config.computeUnits = .all
            model = try MLModel(contentsOf: modelURL, configuration: config)
            if let lblURL = Bundle.main.url(forResource: modelName, withExtension: "txt"),
               let text = try? String(contentsOf: lblURL, encoding: .utf8) {
                labels = text.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            }
            if let calURL = Bundle.main.url(forResource: calibrationName, withExtension: "json"),
               let data = try? Data(contentsOf: calURL) {
                calibration = try? JSONDecoder().decode(CoreMLCalibration.self, from: data)
            }
            return true
        } catch {
            model = nil
            return false
        }
    }

    /// Returns `(conditionKey, confidence, isOodUncertain, fullDistribution)` or `nil` when CoreML is unavailable.
    func predict(image: UIImage, inputSize: Int = 224) -> (condition: String, confidence: Float, isOod: Bool, distribution: [String: Float])? {
        guard ensureLoaded(), let model = model else { return nil }
        guard let primary = letterbox(image: image, size: inputSize) else { return nil }

        var views: [(UIImage, Float)] = [(primary, 2.0)]
        if let flipped = horizontalFlip(primary) {
            views.append((flipped, 1.5))
        }
        if let inner = innerCrop(primary, insetRatio: 0.08, size: inputSize) {
            views.append((inner, 1.0))
        }

        var weighted: [String: Float] = [:]
        var totalWeight: Float = 0
        for (view, wt) in views {
            guard let pb = pixelBuffer(from: view, size: inputSize),
                  let feat = try? MLDictionaryFeatureProvider(dictionary: ["image": MLFeatureValue(pixelBuffer: pb)]),
                  let out = try? model.prediction(from: feat) else {
                continue
            }
            let probs = calibrate(rawProbabilities(from: out))
            for (lbl, p) in probs {
                weighted[lbl, default: 0] += p * wt
            }
            totalWeight += wt
        }
        guard totalWeight > 0, !weighted.isEmpty else { return nil }
        let avg = weighted.mapValues { $0 / totalWeight }

        let melanomaProb = avg.reduce(Float(0)) { acc, kv in
            Self.mapToConditionOrNull(kv.key) == "acral_melanoma" ? acc + kv.value : acc
        }
        let sorted = avg.sorted { $0.value > $1.value }
        guard let top = sorted.first,
              let rawCondition = Self.mapToConditionOrNull(top.key) else {
            return nil
        }

        let condition = melanomaProb >= Self.melanomaSafetyAlertThreshold ? "acral_melanoma" : rawCondition
        let confidence = (condition == "acral_melanoma" && rawCondition != "acral_melanoma") ? melanomaProb : top.value
        let entropy = Self.normalizedEntropy(Array(avg.values))
        let oodThreshold = calibration?.ood_max_prob_threshold ?? 0.30
        let isOod = condition != "acral_melanoma" && confidence < oodThreshold && entropy > 0.85
        return (condition, confidence, isOod, avg)
    }

    private func rawProbabilities(from output: MLFeatureProvider) -> [String: Float] {
        for name in output.featureNames {
            if let dict = output.featureValue(for: name)?.dictionaryValue as? [String: NSNumber] {
                return dict.mapValues { $0.floatValue }
            }
            if let arr = output.featureValue(for: name)?.multiArrayValue, !labels.isEmpty {
                var map: [String: Float] = [:]
                let count = min(arr.count, labels.count)
                for i in 0..<count {
                    map[labels[i]] = arr[i].floatValue
                }
                return map
            }
        }
        return [:]
    }

    private func calibrate(_ raw: [String: Float]) -> [String: Float] {
        guard !raw.isEmpty else { return raw }
        let orderedKeys = labels.isEmpty ? raw.keys.sorted() : labels
        let temp = max(calibration?.temperature ?? 1.0, 1e-4)
        let biases = calibration?.class_biases ?? []
        var logits: [Float] = []
        for (i, k) in orderedKeys.enumerated() {
            let p = max(raw[k] ?? 1e-7, 1e-7)
            let b = i < biases.count ? biases[i] : 0
            logits.append(log(p) / temp + b)
        }
        let maxL = logits.max() ?? 0
        let exps = logits.map { exp($0 - maxL) }
        let sumE = max(exps.reduce(0, +), 1e-7)
        var out: [String: Float] = [:]
        for (i, k) in orderedKeys.enumerated() {
            out[k] = exps[i] / sumE
        }
        return out
    }

    static func normalizedEntropy(_ probs: [Float]) -> Float {
        guard probs.count > 1 else { return 0 }
        let h = -probs.reduce(Float(0)) { acc, p in
            let cp = max(p, 1e-7)
            return acc + cp * log(cp)
        }
        return min(max(h / log(Float(probs.count)), 0), 1)
    }

    static func mapToConditionOrNull(_ rawLabel: String) -> String? {
        let l = rawLabel.trimmingCharacters(in: .whitespaces).lowercased()
        if l.isEmpty || l.hasPrefix("class_") || l == "unknown" { return nil }
        if l.contains("healthy") || l.contains("normal") { return "healthy" }
        if l.contains("acral") || l.contains("melanoma") { return "acral_melanoma" }
        if l.contains("melanonychia") { return "melanonychia" }
        if l.contains("onycholysis") { return "onycholysis" }
        if l.contains("terry") { return "terrys_nail" }
        if l.contains("onychomycosis") || l.contains("fungal") || l.contains("fungus") { return "onychomycosis" }
        if l.contains("pitting") || l.contains("psoriasis") { return "nail_pitting" }
        if l.contains("onychogryphosis") { return "onychogryphosis" }
        if l.contains("clubbing") { return "clubbing" }
        if l.contains("blue") { return "cyanosis" }
        if l.contains("beau") { return "beaus_lines" }
        if l.contains("koilonychia") || l.contains("spoon") { return "spoon_nails" }
        if l.contains("muehrcke") { return "muehrckes_lines" }
        return nil
    }

    private func letterbox(image: UIImage, size: Int) -> UIImage? {
        let w = image.size.width
        let h = image.size.height
        guard w > 0, h > 0 else { return nil }
        let target = CGFloat(size)
        let scale = target / max(w, h)
        let nw = max(1, min(target, round(w * scale)))
        let nh = max(1, min(target, round(h * scale)))
        let ox = floor((target - nw) / 2)
        let oy = floor((target - nh) / 2)

        UIGraphicsBeginImageContextWithOptions(CGSize(width: target, height: target), true, 1.0)
        defer { UIGraphicsEndImageContext() }
        UIColor(red: 128.0 / 255.0, green: 128.0 / 255.0, blue: 128.0 / 255.0, alpha: 1.0).setFill()
        UIRectFill(CGRect(x: 0, y: 0, width: target, height: target))
        image.draw(in: CGRect(x: ox, y: oy, width: nw, height: nh))
        return UIGraphicsGetImageFromCurrentImageContext()
    }

    private func horizontalFlip(_ image: UIImage) -> UIImage? {
        UIGraphicsBeginImageContextWithOptions(image.size, true, 1.0)
        defer { UIGraphicsEndImageContext() }
        guard let ctx = UIGraphicsGetCurrentContext() else { return nil }
        ctx.translateBy(x: image.size.width, y: 0)
        ctx.scaleBy(x: -1.0, y: 1.0)
        image.draw(in: CGRect(origin: .zero, size: image.size))
        return UIGraphicsGetImageFromCurrentImageContext()
    }

    private func innerCrop(_ image: UIImage, insetRatio: CGFloat, size: Int) -> UIImage? {
        guard let cg = image.cgImage else { return nil }
        let w = CGFloat(cg.width), h = CGFloat(cg.height)
        let rect = CGRect(x: w * insetRatio, y: h * insetRatio, width: w * (1 - 2 * insetRatio), height: h * (1 - 2 * insetRatio))
        guard let cropped = cg.cropping(to: rect) else { return nil }
        return letterbox(image: UIImage(cgImage: cropped), size: size)
    }

    private func pixelBuffer(from image: UIImage, size: Int) -> CVPixelBuffer? {
        let attrs: [String: Any] = [
            kCVPixelBufferCGImageCompatibilityKey as String: true,
            kCVPixelBufferCGBitmapContextCompatibilityKey as String: true,
        ]
        var pb: CVPixelBuffer?
        let status = CVPixelBufferCreate(kCFAllocatorDefault, size, size, kCVPixelFormatType_32ARGB, attrs as CFDictionary, &pb)
        guard status == kCVReturnSuccess, let buffer = pb else { return nil }
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let base = CVPixelBufferGetBaseAddress(buffer),
              let ctx = CGContext(
                  data: base,
                  width: size,
                  height: size,
                  bitsPerComponent: 8,
                  bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
                  space: CGColorSpaceCreateDeviceRGB(),
                  bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue
              ) else { return nil }
        ctx.translateBy(x: 0, y: CGFloat(size))
        ctx.scaleBy(x: 1, y: -1)
        UIGraphicsPushContext(ctx)
        image.draw(in: CGRect(x: 0, y: 0, width: size, height: size))
        UIGraphicsPopContext()
        return buffer
    }
}
