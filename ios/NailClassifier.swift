import UIKit

struct NailClassifier {
    
    static func classify(image: UIImage, imagePath: String) -> NailAnalysisResult {
        // Phase E parity: prefer bundled CoreML model (+ calibration JSON) when available,
        // falling back seamlessly to heuristic CV extraction otherwise.
        if let ml = CoreMLNailClassifier.shared.predict(image: image) {
            if ml.isOod {
                return NailAnalysisResult(
                    id: UUID().uuidString,
                    date: ISO8601DateFormatter().string(from: Date()),
                    imagePath: imagePath,
                    symptoms: ["인식 신뢰도 낮음 — 재촬영 권장"],
                    deficientNutrients: [],
                    sufficientNutrients: [],
                    overallAdvice: "조명·반사광·초점 또는 매니큐어 등으로 정확한 손톱 인식이 어렵습니다. 밝은 자연광에서 손톱 중앙이 선명하게 보이도록 다시 촬영해 주세요.",
                    symptomRegions: []
                )
            }
            return buildResultFromConditions(activeConditions: [ml.condition], imagePath: imagePath, image: image)
        }
        // Fallback: vision rule extractor
        let features = NailFeatureExtractor.extract(image: image)
        return buildResultFromFeatures(features: features, imagePath: imagePath, image: image)
    }
    
    private static func localizeSymptoms(label: String, image: UIImage) -> [SymptomRegion] {
        var regions: [SymptomRegion] = []
        guard let cgImage = image.cgImage else { return regions }
        
        let width = image.size.width
        let height = image.size.height
        if width <= 0 || height <= 0 { return regions }
        
        // 1. Calculate Android-equivalent camera crop region (60% width, 1.33 aspect ratio)
        let cropW = Int(width * 0.6)
        let cropH = Int(Double(cropW) * 1.33)
        let cropX = Int((width - CGFloat(cropW)) / 2)
        let cropY = Int((height - CGFloat(cropH)) / 2)
        
        let safeX = max(0, min(cropX, Int(width) - cropW))
        let safeY = max(0, min(cropY, Int(height) - cropH))
        
        let cropW_safe = min(cropW, Int(width) - safeX)
        let cropH_safe = min(cropH, Int(height) - safeY)
        
        // 2. Render safe area to 150x200 buffer
        let scanW = 150
        let scanH = 200
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        var pixelData = [UInt8](repeating: 0, count: scanW * scanH * 4)
        
        guard let croppedImage = cgImage.cropping(to: CGRect(x: safeX, y: safeY, width: cropW_safe, height: cropH_safe)),
              let context = CGContext(
                  data: &pixelData,
                  width: scanW,
                  height: scanH,
                  bitsPerComponent: 8,
                  bytesPerRow: scanW * 4,
                  space: colorSpace,
                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
              ) else {
            return regions
        }
        
        context.draw(croppedImage, in: CGRect(x: 0, y: 0, width: scanW, height: scanH))
        
        var vSum = 0.0
        var allV = [Double](repeating: 0.0, count: scanW * scanH)
        for y in 0..<scanH {
            for x in 0..<scanW {
                let offset = (y * scanW + x) * 4
                let r = Double(pixelData[offset])
                let g = Double(pixelData[offset+1])
                let b = Double(pixelData[offset+2])
                let maxVal = max(r, max(g, b)) / 255.0
                allV[y * scanW + x] = maxVal
                vSum += maxVal
            }
        }
        let avgV = vSum / Double(scanW * scanH)
        let whiteVThreshold = min(max(avgV * 1.35, 0.60), 0.92)
        
        switch label.lowercased() {
        case "white_spots":
            var minX = 150; var maxX = 0; var minY = 200; var maxY = 0
            var foundCount = 0
            for y in 40..<160 {
                for x in 30..<120 {
                    let offset = (y * scanW + x) * 4
                    let r = Double(pixelData[offset])
                    let g = Double(pixelData[offset+1])
                    let b = Double(pixelData[offset+2])
                    
                    let maxColor = max(r, max(g, b))
                    let minColor = min(r, min(g, b))
                    let delta = maxColor - minColor
                    let s = maxColor > 0 ? delta / maxColor : 0.0
                    let v = maxColor / 255.0
                    
                    if s < 0.15 && v > whiteVThreshold && v > avgV * 1.15 {
                        if x < minX { minX = x }
                        if x > maxX { maxX = x }
                        if y < minY { minY = y }
                        if y > maxY { maxY = y }
                        foundCount += 1
                    }
                }
            }
            
            if foundCount >= 3 {
                let relXMin = (CGFloat(safeX) + (CGFloat(minX) / 150.0) * CGFloat(cropW_safe)) / width
                let relXMax = (CGFloat(safeX) + (CGFloat(maxX) / 150.0) * CGFloat(cropW_safe)) / width
                let relYMin = (CGFloat(safeY) + (CGFloat(minY) / 200.0) * CGFloat(cropH_safe)) / height
                let relYMax = (CGFloat(safeY) + (CGFloat(maxY) / 200.0) * CGFloat(cropH_safe)) / height
                
                regions.append(SymptomRegion(
                    id: "white_spots_region_1",
                    xMin: max(0.1, relXMin),
                    yMin: max(0.1, relYMin),
                    xMax: min(0.9, relXMax),
                    yMax: min(0.9, relYMax)
                ))
            } else {
                regions.append(SymptomRegion(id: "white_spots_region_2", xMin: 0.40, yMin: 0.40, xMax: 0.60, yMax: 0.60))
            }
            
        case "vertical_ridges":
            var colGradients = [Double](repeating: 0.0, count: scanW)
            for x in 20..<129 {
                var gradSum = 0.0
                for y in 30..<170 {
                    let vSelf = allV[y * scanW + x]
                    let vRight = allV[y * scanW + (x + 1)]
                    gradSum += abs(vSelf - vRight)
                }
                colGradients[x] = gradSum
            }
            
            let bestCol = (20..<129).max(by: { colGradients[$0] < colGradients[$1] }) ?? 75
            let meanGrad = colGradients.reduce(0, +) / Double(colGradients.count)
            let thresholdGrad = meanGrad * 1.22
            
            var scanMinX = 150
            var scanMaxX = 0
            for x in 20..<129 {
                if colGradients[x] > thresholdGrad {
                    if x < scanMinX { scanMinX = x }
                    if x > scanMaxX { scanMaxX = x }
                }
            }
            if scanMaxX <= scanMinX {
                scanMinX = max(15, bestCol - 6)
                scanMaxX = min(135, bestCol + 6)
            }
            
            let relXMin = (CGFloat(safeX) + (CGFloat(scanMinX) / 150.0) * CGFloat(cropW_safe)) / width
            let relXMax = (CGFloat(safeX) + (CGFloat(scanMaxX) / 150.0) * CGFloat(cropW_safe)) / width
            
            regions.append(SymptomRegion(
                id: "vertical_ridges_region",
                xMin: relXMin,
                yMin: 0.28,
                xMax: relXMax,
                yMax: 0.72
            ))
            
        case "spoon_nails":
            regions.append(SymptomRegion(id: "spoon_nails_region_1", xMin: 0.3, yMin: 0.35, xMax: 0.7, yMax: 0.65))
            
        case "brittle":
            regions.append(SymptomRegion(id: "brittle_region", xMin: 0.25, yMin: 0.15, xMax: 0.75, yMax: 0.40))
            
        case "onychomycosis":
            var minX = 150; var maxX = 0; var minY = 200; var maxY = 0
            var foundCount = 0
            for y in 25..<175 {
                for x in 20..<130 {
                    let offset = (y * scanW + x) * 4
                    let r = Double(pixelData[offset])
                    let g = Double(pixelData[offset+1])
                    let b = Double(pixelData[offset+2])
                    
                    let maxColor = max(r, max(g, b))
                    let minColor = min(r, min(g, b))
                    let delta = maxColor - minColor
                    
                    var h = 0.0
                    if delta > 0 {
                        if maxColor == r {
                            h = (g - b) / delta
                        } else if maxColor == g {
                            h = 2.0 + (b - r) / delta
                        } else {
                            h = 4.0 + (r - g) / delta
                        }
                        h *= 60.0
                        if h < 0 { h += 360.0 }
                    }
                    
                    if delta > 15 && h >= 18.0 && h <= 68.0 && maxColor > 60 {
                        if x < minX { minX = x }
                        if x > maxX { maxX = x }
                        if y < minY { minY = y }
                        if y > maxY { maxY = y }
                        foundCount += 1
                    }
                }
            }
            
            if foundCount >= 5 {
                let relXMin = (CGFloat(safeX) + (CGFloat(minX) / 150.0) * CGFloat(cropW_safe)) / width
                let relXMax = (CGFloat(safeX) + (CGFloat(maxX) / 150.0) * CGFloat(cropW_safe)) / width
                let relYMin = (CGFloat(safeY) + (CGFloat(minY) / 200.0) * CGFloat(cropH_safe)) / height
                let relYMax = (CGFloat(safeY) + (CGFloat(maxY) / 200.0) * CGFloat(cropH_safe)) / height
                
                regions.append(SymptomRegion(
                    id: "onychomycosis_region_1",
                    xMin: max(0.1, relXMin),
                    yMin: max(0.1, relYMin),
                    xMax: min(0.9, relXMax),
                    yMax: min(0.9, relYMax)
                ))
            } else {
                regions.append(SymptomRegion(id: "onychomycosis_region_2", xMin: 0.25, yMin: 0.2, xMax: 0.75, yMax: 0.4))
            }
            
        case "melanonychia":
            var colSums = [Double](repeating: 0.0, count: scanW)
            for x in 20..<130 {
                var sum = 0.0
                for y in 25..<175 {
                    sum += allV[y * scanW + x]
                }
                colSums[x] = sum
            }
            
            let minCol = (20..<130).min(by: { colSums[$0] < colSums[$1] }) ?? 75
            let minX = max(15, minCol - 4)
            let maxX = min(135, minCol + 4)
            
            let relXMin = (CGFloat(safeX) + (CGFloat(minX) / 150.0) * CGFloat(cropW_safe)) / width
            let relXMax = (CGFloat(safeX) + (CGFloat(maxX) / 150.0) * CGFloat(cropW_safe)) / width
            
            regions.append(SymptomRegion(
                id: "melanonychia_region",
                xMin: relXMin,
                yMin: 0.18,
                xMax: relXMax,
                yMax: 0.82
            ))
            
        default:
            break
        }
        
        return regions
    }
    
    private static func buildResultFromFeatures(features: NailFeatures, imagePath: String, image: UIImage) -> NailAnalysisResult {
        var activeConditions: [String] = []
        
        if features.hasWhiteSpots {
            activeConditions.append("white_spots")
        }
        if features.isUnevenTexture {
            activeConditions.append("vertical_ridges")
        }
        if features.isDarkEdges {
            activeConditions.append("spoon_nails")
        }
        if (features.isPale || features.isLowRedness) && !features.isDarkEdges {
            activeConditions.append("pale_nail_bed")
        }
        
        if activeConditions.isEmpty {
            activeConditions.append("healthy")
        }
        return buildResultFromConditions(activeConditions: activeConditions, imagePath: imagePath, image: image)
    }

    private static func buildResultFromConditions(activeConditions: [String], imagePath: String, image: UIImage) -> NailAnalysisResult {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        let dateStr = formatter.string(from: Date())
        let mockId = UUID().uuidString

        var regions: [SymptomRegion] = []
        for condition in activeConditions where condition != "healthy" {
            regions.append(contentsOf: localizeSymptoms(label: condition, image: image))
        }
        
        // Single condition translation logic
        var symptoms: [String] = []
        var deficient: [NutrientDetail] = []
        var sufficient: [SufficientNutrientDetail] = []
        var advice = ""
        
        for condition in activeConditions {
            switch condition {
            case "white_spots":
                symptoms.append("흰 반점 (백색선조)")
                deficient.append(NutrientDetail(name: "아연", status: "결핍 위험", severity: "보통", description: "손톱의 세포 분열에 기여하는 아연이 결핍되어 단백질 합성 장애로 생성된 흰색 불완전 각화층입니다.", foods: ["굴", "소고기", "달걀노른자", "견과류"]))
                deficient.append(NutrientDetail(name: "칼슘", status: "보조 결핍", severity: "낮음", description: "골밀도 유지와 손톱 지지 구조 강도 강화를 돕습니다.", foods: ["우유", "치즈", "멸치", "두부"]))
                sufficient.append(SufficientNutrientDetail(name: "비타민 D", description: "아연 및 칼슘의 대사 활성을 돕는 인자입니다."))
                advice += "아연이 부족하면 손톱 밑바닥의 세포 성장이 방해받아 미세한 공기 주머니가 형성되면서 하얀 반점으로 드러납니다. 굴이나 견과류, 양질의 고기 단백질을 섭취해 주는 것이 좋습니다.\n\n"
                
            case "vertical_ridges":
                symptoms.append("세로 홈 / 세로줄 결")
                deficient.append(NutrientDetail(name: "비오틴", status: "결핍 위험", severity: "보통", description: "케라틴 단백질의 황 화합물 가교 결합을 형성하는 필수 보효소로, 결핍 시 두께가 얇아지며 결이 울퉁불퉁해집니다.", foods: ["귀리", "바나나", "시금치", "연어"]))
                deficient.append(NutrientDetail(name: "수분", status: "만성 부족", severity: "보통", description: "노화 및 수분 섭취 부족으로 손톱 베드가 건조해져 요철이 선명해지는 원인입니다.", foods: ["물 하루 1.5L", "오이", "수박"]))
                sufficient.append(SufficientNutrientDetail(name: "비타민 E", description: "항산화 보습 작용으로 거친 텍스처 현상을 예방합니다."))
                advice += "손톱의 수분과 단백질 탄력이 줄어들면 세로 홈이 발생합니다. 비오틴(B7) 영양제를 권장하며, 핸드크림이나 네일오일로 표면 보습에 신경 써 주세요.\n\n"
                
            case "spoon_nails":
                symptoms.append("숟가락 손톱 (철결핍성 함몰 징후)")
                deficient.append(NutrientDetail(name: "철분", status: "주의 및 관리 요망", severity: "높음", description: "적혈구 헤모글로빈 생성을 방해하여 손톱이 숟가락 형태로 휘는 함몰 현상을 유발합니다.", foods: ["시금치", "붉은 살코기", "조개류", "건포도"]))
                deficient.append(NutrientDetail(name: "엽산 (비타민 B9)", status: "보조 결핍", severity: "보통", description: "철분 대사 및 혈액 순환 조직 활성을 촉진합니다.", foods: ["브로콜리", "아스파라거스", "오렌지"]))
                sufficient.append(SufficientNutrientDetail(name: "비타민 C", description: "철분의 체내 흡수율을 대폭 끌어올려 주는 시너지 영양소입니다."))
                advice += "손톱 중심부가 오목하게 들어가며 주변부가 뜨는 경우 철 결핍성 빈혈(Koilonychia)의 전조 증상일 수 있습니다. 철분 함유 음식과 함께 비타민 C를 섭취하세요.\n\n"

            case "pale_nail_bed":
                symptoms.append("창백한 네일베드 / 낮은 혈색")
                deficient.append(NutrientDetail(name: "철분", status: "점검 권장", severity: "보통", description: "네일베드가 창백하거나 혈색이 낮은 경우 철결핍성 빈혈이나 말초 혈류 저하 가능성이 있습니다.", foods: ["붉은 살코기", "시금치", "조개류"]))
                advice += "손톱 밑 혈색이 창백하게 측정되었습니다. 자연광에서 재촬영하고 증상 지속 시 혈액검사를 권장합니다.\n\n"
                
            case "brittle":
                symptoms.append("갈라짐 및 깨짐 (연조증)")
                deficient.append(NutrientDetail(name: "비오틴", status: "결핍 위험", severity: "보통", description: "케라틴 단백질 생성을 방해하여 두께가 얇아지며 손톱 끝부분이 쉽게 찢어지거나 갈라집니다.", foods: ["귀리", "달걀", "연어", "바나나"]))
                deficient.append(NutrientDetail(name: "콜라겐", status: "보조 결핍", severity: "보통", description: "손톱 판 조직의 유연성과 탄력을 담당하는 고분자 단백질입니다.", foods: ["피시 콜라겐", "돼지 껍데기", "닭발"]))
                sufficient.append(SufficientNutrientDetail(name: "셀레늄", description: "케라틴 생성 및 활성산소로부터 조갑 기질 세포를 보호합니다."))
                advice += "끝부분이 쉽게 쪼개지거나 부서지는 현상은 단백질 보효소인 비오틴 결핍의 영향이 큽니다. 달걀이나 연어 등의 섭취와 손톱 강화제 도포를 권장합니다.\n\n"

            case "beaus_lines":
                symptoms.append("손톱 가로줄 및 수평 홈 (Beau's Lines)")
                deficient.append(NutrientDetail(name: "아연 (Zinc)", status: "결핍 위험", severity: "높음", description: "손톱 기질 세포 분열이 일시 중단되어 나타나는 수평 홈은 급성 스트레스·고열 및 아연 결핍과 연관됩니다.", foods: ["굴", "소고기", "호박씨", "달걀노른자"]))
                deficient.append(NutrientDetail(name: "단백질 (Protein)", status: "결핍 위험", severity: "높음", description: "케라틴 합성 저하로 손톱 판 두께가 일시 감소할 수 있습니다.", foods: ["닭가슴살", "연어", "두부", "달걀"]))
                advice += "가로 홈(Beau's Lines)은 과거 급성 스트레스·질환 또는 영양 결핍의 흔적일 수 있습니다. 아연과 단백질 섭취 및 충분한 휴식을 권장합니다.\n\n"

            case "onychomycosis":
                symptoms.append("조갑진균증 및 각질 비후 (Onychomycosis)")
                deficient.append(NutrientDetail(name: "아연 (Zinc)", status: "면역 점검", severity: "높음", description: "진균 방어 및 상피 재생과 관련된 아연 균형 점검이 필요합니다.", foods: ["굴", "소고기", "호박씨"]))
                advice += "조갑진균증(무좀) 의심 소견입니다. 영양 보충만으로 치료되지 않으므로 피부과 전문의의 항진균 진료를 권장합니다.\n\n"

            case "melanonychia":
                symptoms.append("세로 흑색선조 밴드 (Longitudinal Melanonychia)")
                deficient.append(NutrientDetail(name: "비타민 B12", status: "점검 권장", severity: "높음", description: "멜라닌 색소 침착 및 비타민 B12 결핍과 연관될 수 있습니다.", foods: ["연어", "달걀", "조개류"]))
                advice += "세로 흑색선조는 폭이 3mm 이상 넓어지거나 주변 피부로 번지면 즉시 피부과 전문의 정밀 진찰(더모스코피)을 받으셔야 합니다.\n\n"

            case "acral_melanoma":
                symptoms.append("말단 흑자성 흑색종 의심 병변 (Acral Lentiginous Melanoma)")
                advice += "⚠️ 주의: 비정상적인 어두운 색소 병변이 감지되었습니다. 영양 결핍으로 해석하지 말고 즉시 피부과 전문의의 정밀 진찰(더모스코피 등)을 받으세요.\n\n"

            case "onycholysis":
                symptoms.append("조갑박리증 의심 (Onycholysis)")
                deficient.append(NutrientDetail(name: "비오틴 (Biotin)", status: "점검 권장", severity: "보통", description: "손톱 판과 네일베드 결합 약화 시 비오틴·단백질 균형 관리가 도움이 됩니다.", foods: ["계란 노른자", "아몬드", "연어"]))
                advice += "손톱 끝이 들뜨는 패턴은 외상·습기·진균·갑상선 이상이 원인일 수 있으므로 지속 시 피부과 진료를 권장합니다.\n\n"

            case "terrys_nail":
                symptoms.append("테리 손톱 의심 / 근위부 창백 (Terry's Nail)")
                deficient.append(NutrientDetail(name: "철분 (Iron)", status: "점검 권장", severity: "보통", description: "전반적 창백함과 관련해 철분·단백질 상태 점검을 고려할 수 있습니다.", foods: ["붉은 고기", "시금치", "달걀"]))
                advice += "조명·노화로 유사하게 보일 수 있으나 간·신장·심장 기능 및 빈혈과 연관될 수 있어 여러 손가락에서 지속되면 내과 상담을 권장합니다.\n\n"

            case "cyanosis":
                symptoms.append("청색 손가락 / 저혈색 의심 (Cyanosis)")
                deficient.append(NutrientDetail(name: "철분 (Iron)", status: "점검 권장", severity: "보통", description: "말초 혈류 또는 산소 포화도 저하와 함께 철결핍 여부를 점검하세요.", foods: ["붉은 고기", "시금치", "조개류"]))
                advice += "호흡곤란이나 지속적인 청색증이 동반되면 즉시 의료기관을 방문하세요.\n\n"

            case "clubbing":
                symptoms.append("곤봉지 의심 패턴 (Digital Clubbing)")
                advice += "곤봉지는 단순 영양 결핍보다 심폐 질환 등과 연관될 수 있으므로 내과 전문의 상담을 권장합니다.\n\n"

            case "nail_pitting":
                symptoms.append("손톱 미세 함몰 / 패임 의심 (Nail Pitting)")
                deficient.append(NutrientDetail(name: "아연 (Zinc)", status: "점검 권장", severity: "보통", description: "각화 이상으로 미세 패임이 나타날 수 있어 아연·비오틴 균형이 중요합니다.", foods: ["굴", "아몬드", "계란 노른자"]))
                advice += "건선·습진·원형탈모 등과 연관될 수 있으므로 반복되면 피부과 상담을 권장합니다.\n\n"

            case "onychogryphosis":
                symptoms.append("조갑구만증 / 손톱 과비후 의심 (Onychogryphosis)")
                deficient.append(NutrientDetail(name: "아연 (Zinc)", status: "점검 권장", severity: "보통", description: "상피·각질 재생을 위한 아연 및 단백질 균형을 점검하세요.", foods: ["굴", "소고기", "달걀"]))
                advice += "외상·말초혈관 질환·진균 감염 감별이 필요하므로 피부과 전문의 진료를 권장합니다.\n\n"

            case "spoon_nails":
                symptoms.append("숟가락 모양 굽어짐 (Koilonychia)")
                deficient.append(NutrientDetail(name: "철분 (Iron)", status: "결핍 위험", severity: "높음", description: "손톱 끝이 뒤집어지고 가운데가 오목해지는 현상은 철분 결핍성 빈혈의 주요 징후일 수 있습니다.", foods: ["붉은 고기", "시금치", "렌틸콩", "조개류"]))
                deficient.append(NutrientDetail(name: "단백질 (Protein)", status: "보조 결핍", severity: "보통", description: "손톱 판 두께와 탄력 유지를 위해 충분한 단백질 섭취가 필요합니다.", foods: ["닭가슴살", "달걀", "두부", "생선"]))
                advice += "숟가락 손톱(Koilonychia) 의심 소견입니다. 비타민 C와 함께 철분 섭취를 늘리고 지속 시 혈액검사를 권장합니다.\n\n"

            case "muehrckes_lines":
                symptoms.append("뮤어케 선 / 짝지은 흰 가로줄 (Muehrcke's Lines)")
                deficient.append(NutrientDetail(name: "단백질 (Protein)", status: "점검 권장", severity: "보통", description: "혈청 알부민 저하 등과 연관될 수 있어 양질의 단백질 균형 점검이 도움이 됩니다.", foods: ["달걀", "생선", "닭가슴살", "두부"]))
                advice += "여러 손가락에 나란한 흰색 가로줄이 지속되면 간·신장 기능 및 저알부민혈증 확인을 위해 내과 진료를 권장합니다.\n\n"

            case "lunula_abnormality":
                symptoms.append("반월 결손 및 순환 저하 (Lunula Abnormality)")
                deficient.append(NutrientDetail(name: "철분 (Iron)", status: "점검 권장", severity: "높음", description: "근위부 반월 소실·변색은 빈혈 및 말초 순환 저하 징후일 수 있습니다.", foods: ["붉은 고기", "시금치", "조개류"]))
                advice += "철분과 비타민 C를 함께 섭취하고 증상 지속 시 혈액검사를 권장합니다.\n\n"
                
            case "healthy":
                advice += "손톱이 투명한 연분홍빛을 띠고 요철이 없으며 단단하여 매우 이상적인 영양 밸런스를 유지하고 있습니다. 현재의 영양 습관을 계속 유지해 주세요."
                
            default:
                break
            }
        }
        
        return NailAnalysisResult(
            id: mockId,
            date: dateStr,
            imagePath: imagePath,
            symptoms: symptoms.isEmpty ? ["특이사항 없음 (건강함)"] : Array(Set(symptoms)),
            deficientNutrients: deficient,
            sufficientNutrients: sufficient,
            overallAdvice: advice.trimmingCharacters(in: .whitespacesAndNewlines),
            symptomRegions: regions
        )
    }
}
