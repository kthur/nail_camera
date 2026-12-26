package com.example.nailnutri.analysis

import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.data.SufficientNutrientDetail

data class SymptomAnalysisOutput(
    val detectedSymptoms: List<String>,
    val deficientNutrients: List<NutrientDetail>,
    val sufficientNutrients: List<SufficientNutrientDetail>,
    val advice: String
)

object SymptomNutrientEngine {

    private data class SymptomRule(
        val keywords: List<String>,
        val symptomLabel: String,
        val nutrient: NutrientDetail
    )

    private val negationTokens = listOf(
        "않고", "않아", "않습", "않네", "않음", "없고", "없어", "없습", "없음", "아니",
        "아닌", "아닐", "아냐", "건 아니", "전혀", "안 ", "못 ", "정상", "괜찮",
        "좋아졌", "좋아짐", "사라졌", "사라짐", "없어졌", "나아졌", "낮대"
    )

    private val rules = listOf(
        // 1. 구강 점막 / 만성 피로 (tightened: use "기력이 없" / "기력 없" instead of bare "기력")
        SymptomRule(
            keywords = listOf("입안", "입병", "헐어", "헐고", "헐었", "헐음", "설염", "피곤", "피로", "번아웃", "기력이 없", "기력 없", "힘이 없", "기운이 없", "졸음", "졸려", "나른"),
            symptomLabel = "구강 점막 재생 저하 및 만성 피로",
            nutrient = NutrientDetail(
                name = "비타민 B군 (B2/B6/B12)",
                severity = "Moderate",
                symptomExplanation = "음성 증상 분석 결과, 구강 점막 헐음 및 만성 피로는 체내 비타민 B군 코엔자임 결핍과 밀접하게 연관되어 있습니다.",
                recommendedFoods = listOf("계란", "우유", "시금치", "닭고기", "연어")
            )
        ),
        // 2. 눈밑 떨림 / 근육 경련 / 수면 장애 (tightened: removed bare "잠", "쥐")
        SymptomRule(
            keywords = listOf("눈밑", "떨림", "떨리", "경련", "다리에 쥐", "쥐가 나", "불면", "수면 장애", "수면 부족", "잠을 못", "잠이 안", "잠들기", "야간 경련", "다리 저", "다리가 저", "근육통", "근육이 뭉", "근육 뭉침"),
            symptomLabel = "신경-근육 흥분성 증가 (눈밑/근육 미세 떨림)",
            nutrient = NutrientDetail(
                name = "마그네슘",
                severity = "Severe",
                symptomExplanation = "신경 자극 전달 조정 및 근육 이완에 필수적인 마그네슘 부족 시 미세 눈밑 떨림과 근육 경련이 유발될 수 있습니다.",
                recommendedFoods = listOf("아몬드", "바나나", "다크 초콜릿", "시금치", "콩류")
            )
        ),
        // 3. 손톱 약화 / 탈모 (tightened: removed bare "머리", "빠짐", "손톱")
        SymptomRule(
            keywords = listOf("손톱이 약", "손톱 약", "손톱이 얇", "손톱이 갈라", "손톱 갈라", "손톱이 깨", "손톱이 부러", "부러", "갈라", "흰 반점", "흰반점", "탈모", "머리카락", "머리가 빠", "모발", "가늘어"),
            symptomLabel = "손톱 케라틴 및 모질 조직 약화",
            nutrient = NutrientDetail(
                name = "아연 & 비오틴",
                severity = "Moderate",
                symptomExplanation = "단백질 대사 및 케라틴 합성을 돕는 아연과 비오틴이 부족할 경우 손톱 결이 약해지고 쉽게 갈라집니다.",
                recommendedFoods = listOf("굴", "붉은 고기", "계란 노른자", "아몬드", "귀리")
            )
        ),
        // 4. 어지러움 / 빈혈 / 창백함 (tightened: removed bare "숨")
        SymptomRule(
            keywords = listOf("어지러", "어지럽", "빈혈", "창백", "숨이 차", "숨차", "숨이 막", "숨쉬기 힘들", "무기력", "어질", "핑 돌", "눈앞이 캄", "심장이 빨리", "가슴이 두근", "두근거"),
            symptomLabel = "적혈구 헤모글로빈 생성 부족 징후",
            nutrient = NutrientDetail(
                name = "철분 & 비타민 C",
                severity = "Severe",
                symptomExplanation = "산소 운반을 담당하는 철분 수치 저하 시 창백함, 어지럼증, 무기력감이 나타나며, 비타민 C와 함께 섭취 시 흡수율이 증대됩니다.",
                recommendedFoods = listOf("소고기", "시금치", "깻잎", "귤", "브로콜리")
            )
        ),
        // 5. 관절 통증 / 햇빛 부족 (tightened: removed bare "실내")
        SymptomRule(
            keywords = listOf("관절", "뼈가 아", "뼈 약", "무릎", "햇빛", "햇빛을 못", "햇빛 못", "허리 통증", "허리가 아", "등이 아", "골다공", "실내에만", "실내 활동", "야외 활동 부족", "햇볕", "햇볕을 못", "햇볕 못"),
            symptomLabel = "골밀도 유지 및 칼슘 흡수율 저하",
            nutrient = NutrientDetail(
                name = "비타민 D & 칼슘",
                severity = "Moderate",
                symptomExplanation = "실내 활동 증가 및 비타민 D 합성 부족은 칼슘 흡수 장애와 골밀도 약화를 초래할 수 있습니다.",
                recommendedFoods = listOf("연어", "우유", "치즈", "계란 노른자", "표고버섯")
            )
        ),
        // 6. 보우선 (tightened: removed bare "보우")
        SymptomRule(
            keywords = listOf("가로줄", "가로 홈", "가로홈", "보우선", "수평선", "수평 홈"),
            symptomLabel = "손톱 가로 패임 및 일시적 성장 정지 (Beau's Lines)",
            nutrient = NutrientDetail(
                name = "아연 & 단백질",
                severity = "Severe",
                symptomExplanation = "고열, 급성 질환, 중증 대사 스트레스 후 나타나는 손톱 가로 홈(보우선)은 세포 분열 아연 및 케라틴 합성 단백질의 급격한 소모/결핍을 시사합니다.",
                recommendedFoods = listOf("굴", "소고기", "호박씨", "닭가슴살", "달걀")
            )
        ),
        // 7. 반월 결손
        SymptomRule(
            keywords = listOf("반월", "반달이 없", "반월 소실", "반월 이상", "손톱 반달"),
            symptomLabel = "손톱 기저부 반월 소실 및 미세순환 저하",
            nutrient = NutrientDetail(
                name = "철분 & 비타민 B12",
                severity = "Severe",
                symptomExplanation = "손톱 하단 반월(반달)의 소실이나 변색은 만성 빈혈, 헤모글로빈 부족 및 말초 모세혈관 순환 저하와 밀접한 연관이 있습니다.",
                recommendedFoods = listOf("붉은 고기", "시금치", "조개류", "달걀노른자", "연어")
            )
        ),
        // 8. 조갑진균증
        SymptomRule(
            keywords = listOf("무좀", "진균", "곰팡이", "손톱이 두꺼", "노랗게", "황갈색", "조갑진균"),
            symptomLabel = "손발톱 진균 감염 및 각질 비후 (Onychomycosis)",
            nutrient = NutrientDetail(
                name = "아연 & 비타민 A/D",
                severity = "Severe",
                symptomExplanation = "진균 증식 및 각질층 파괴는 면역 방어 영양소(아연, 비타민 A/D) 부족과 연관될 수 있으며 피부과 진료가 필요합니다.",
                recommendedFoods = listOf("굴", "소고기", "당근", "버섯류", "호박씨")
            )
        ),
        // 9. 흑색선조
        SymptomRule(
            keywords = listOf("흑색", "검은 줄", "검은줄", "검은 선", "검은선", "멜라닌", "흑색선조", "검은 세로줄", "검은세로줄"),
            symptomLabel = "손톱 세로 흑색선조 및 멜라닌 색소 과다 침착 (Melanonychia)",
            nutrient = NutrientDetail(
                name = "비타민 B12 & 항산화 영양소",
                severity = "Severe",
                symptomExplanation = "세로 방향의 흑갈색 선조는 비타민 B12 결핍이나 멜라닌 세포 활성과 관련될 수 있으며, 폭이 넓어질 경우 피부과 정밀 검사가 필요합니다.",
                recommendedFoods = listOf("소간", "연어", "참치", "달걀", "브라질너트")
            )
        ),
        // 10. 피부 트러블 (tightened: removed bare "건조")
        SymptomRule(
            keywords = listOf("피부", "여드름", "각질", "트러블", "뾰루지", "피부가 건조", "건조한 피부", "건조해", "피부가 거칠", "피부가 푸석", "푸석", "가렵", "두드러기", "발진"),
            symptomLabel = "피부 장벽 기능 저하 및 피지 조절 이상",
            nutrient = NutrientDetail(
                name = "비타민 A & 오메가-3",
                severity = "Moderate",
                symptomExplanation = "피부 각질 세포 재생을 조절하는 비타민 A와 염증 억제에 필수적인 오메가-3 지방산이 부족할 경우 피부 건조·각질·여드름이 악화됩니다.",
                recommendedFoods = listOf("당근", "고구마", "고등어", "아보카도", "달걀노른자")
            )
        ),
        // 11. 입술 갈라짐 / 구순염
        SymptomRule(
            keywords = listOf("입술", "입꼬리", "구순", "입이 건조", "구강 건조", "입이 마르"),
            symptomLabel = "구순부 점막 재생 장애 및 리보플라빈 결핍 징후",
            nutrient = NutrientDetail(
                name = "비타민 B2 (리보플라빈) & 철분",
                severity = "Moderate",
                symptomExplanation = "입술 양 끝이 갈라지거나 헐고 구강 점막이 건조한 증상은 비타민 B2(리보플라빈)와 철분 부족의 대표적 신호입니다.",
                recommendedFoods = listOf("우유", "요거트", "아몬드", "쇠간", "시금치")
            )
        ),
        // 12. 손발 저림
        SymptomRule(
            keywords = listOf("저림", "저려", "저리고", "찌릿", "손발이 차", "손이 차", "발이 차", "감각이 없", "감각이 둔"),
            symptomLabel = "말초 신경 전도 이상 및 미세순환 저하",
            nutrient = NutrientDetail(
                name = "비타민 B12 & 비타민 E",
                severity = "Severe",
                symptomExplanation = "손발 저림과 찌릿한 감각 이상은 말초 신경 수초를 보호하는 비타민 B12 결핍과 혈행 개선을 돕는 비타민 E 부족과 연관됩니다.",
                recommendedFoods = listOf("연어", "소간", "달걀", "아몬드", "해바라기씨")
            )
        ),
        // 13. 부종 (tightened: removed bare "부어")
        SymptomRule(
            keywords = listOf("부종", "붓기", "얼굴이 붓", "얼굴이 부어", "눈이 붓", "눈이 부어", "다리가 붓", "다리도 부어", "다리가 부어", "손이 붓", "발이 붓", "몸이 부어", "부었"),
            symptomLabel = "체내 수분 조절 이상 및 림프순환 저하",
            nutrient = NutrientDetail(
                name = "칼륨 & 비타민 B1 (티아민)",
                severity = "Moderate",
                symptomExplanation = "세포 삼투압과 수분 균형을 조절하는 칼륨이 부족하면 말초 부종이 발생합니다. 비타민 B1 결핍 역시 부종과 연관될 수 있습니다.",
                recommendedFoods = listOf("바나나", "고구마", "아보카도", "돼지고기", "귀리")
            )
        ),
        // 14. 시력 저하 / 안구 건조
        SymptomRule(
            keywords = listOf("시력", "눈이 침침", "야맹", "눈 피로", "눈이 피로", "눈이 건조", "눈이 뻑뻑", "뻑뻑", "눈이 충혈", "눈이 빨개", "눈이 아프", "안구 건조", "안구가 건조"),
            symptomLabel = "안구 망막 세포 및 시신경 영양 공급 저하",
            nutrient = NutrientDetail(
                name = "비타민 A & 루테인/지아잔틴",
                severity = "Moderate",
                symptomExplanation = "야간 시력을 담당하는 로돕신 합성에 필수적인 비타민 A와 황반 색소를 구성하는 루테인·지아잔틴 부족 시 시력 저하·안구 건조가 발생합니다.",
                recommendedFoods = listOf("당근", "케일", "계란 노른자", "블루베리", "시금치")
            )
        ),
        // 15. 구취 / 소화 불량 (tightened: include "소화 불량", "소화가 잘 안", "소화가 안")
        SymptomRule(
            keywords = listOf("구취", "입냄새", "소화 불량", "소화불량", "소화가 잘 안", "소화가 안", "소화 안", "더부룩", "속이 안 좋", "속이 불편", "배에 가스", "가스가 차", "가스 참", "방귀", "변비", "설사", "장 건강", "장이 안 좋", "장이 불편"),
            symptomLabel = "장내 미생물 불균형 및 소화 효소 활성 저하",
            nutrient = NutrientDetail(
                name = "프로바이오틱스 & 아연",
                severity = "Mild",
                symptomExplanation = "구취 및 소화 불량은 장내 세균총 불균형과 위산 생성에 필요한 아연 결핍의 간접 신호일 수 있습니다.",
                recommendedFoods = listOf("요거트", "김치", "된장", "귀리", "굴")
            )
        ),
        // 16. 집중력 저하 (tightened: include "집중력 떨어", "기억력이 안 좋")
        SymptomRule(
            keywords = listOf("집중력", "집중이 안", "집중이 잘 안", "기억력", "건망", "멍해", "멍하", "머리가 안 돌", "머리가 무거", "브레인 포그", "생각이 안"),
            symptomLabel = "인지 기능 저하 및 신경전달물질 합성 부족",
            nutrient = NutrientDetail(
                name = "오메가-3 & 비타민 B6",
                severity = "Moderate",
                symptomExplanation = "뇌 세포막을 구성하는 DHA(오메가-3)와 신경전달물질 합성에 관여하는 비타민 B6가 부족하면 집중력·기억력이 저하됩니다.",
                recommendedFoods = listOf("고등어", "호두", "아보카도", "닭가슴살", "바나나")
            )
        ),
        // 17. 면역력 저하 (tightened: removed bare "회복")
        SymptomRule(
            keywords = listOf("면역", "감기", "자주 아프", "상처가 안", "상처 회복", "회복이 느", "회복 지연", "낫지 않", "염증", "병에 자주", "잔병"),
            symptomLabel = "면역 세포 활성 저하 및 항산화 방어 체계 약화",
            nutrient = NutrientDetail(
                name = "비타민 C & 아연",
                severity = "Severe",
                symptomExplanation = "면역 세포 증식에 필수적인 비타민 C와 상처 치유·항바이러스 반응에 관여하는 아연 부족 시 잦은 감염과 회복 지연이 나타납니다.",
                recommendedFoods = listOf("귤", "키위", "파프리카", "굴", "호박씨")
            )
        )
    )

    private val clauseSplitRegex = Regex("[,.;!?/]|\\s+(?:그리고|하지만|그런데|근데|반면)\\s+")

    private val privativeMarkers = listOf("없", "못", "않", "안 ", " 안", "안되", "안돼", "안 좋", "떨어", "부족", "불량", "느리", "지연")

    internal fun isKeywordNegated(clause: String, keyword: String): Boolean {
        // Keywords that already encode symptomatic absence/impairment (e.g. "기력이 없", "소화가 잘 안", "잠을 못")
        if (privativeMarkers.any { keyword.contains(it) }) return false

        val idx = clause.indexOf(keyword)
        if (idx < 0) return false
        val afterStart = (idx + keyword.length).coerceAtMost(clause.length)
        val localAfter = clause.substring(afterStart, (afterStart + 12).coerceAtMost(clause.length))
        val localBefore = clause.substring((idx - 6).coerceAtLeast(0), idx)

        // Do NOT treat impairment phrases ("기억력이 안 좋아", "소화가 안 되고", "집중력이 떨어") as negation
        if (localAfter.contains("안 좋") || localAfter.contains("안 되") || localAfter.contains("안 돼") ||
            localAfter.contains("안 낫") || localAfter.contains("떨어") || localAfter.contains("저하")) {
            return false
        }

        val hasAttachedNegationPrefix = localBefore.endsWith("안") &&
            !localAfter.contains("좋") && !localAfter.contains("되") && !localAfter.contains("돼")

        return hasAttachedNegationPrefix || negationTokens.any { neg ->
            localAfter.contains(neg) ||
                (neg in listOf("안 ", "못 ") && localBefore.endsWith(neg)) ||
                (neg == "전혀" && localBefore.contains(neg))
        }
    }

    fun analyzeSymptomText(text: String): SymptomAnalysisOutput {
        val lowerText = text.trim().lowercase()
        val clauses = lowerText.split(clauseSplitRegex).map { it.trim() }.filter { it.isNotEmpty() }

        val detectedSymptoms = mutableListOf<String>()
        val nutrientByKey = linkedMapOf<String, NutrientDetail>()
        val sufficientNutrients = mutableListOf<SufficientNutrientDetail>()

        for (rule in rules) {
            val matched = clauses.any { clause ->
                rule.keywords.any { kw -> clause.contains(kw) && !isKeywordNegated(clause, kw) }
            }
            if (matched) {
                detectedSymptoms.add(rule.symptomLabel)
                val key = NutritionTaxonomy.primaryKey(rule.nutrient.name)
                val existing = nutrientByKey[key]
                if (existing == null) {
                    nutrientByKey[key] = rule.nutrient
                } else {
                    // Deduplicate identical nutrient entries, retaining higher severity and merged foods
                    val keepSev = if (NutritionTaxonomy.parseSeverity(rule.nutrient.severity).score >
                        NutritionTaxonomy.parseSeverity(existing.severity).score
                    ) rule.nutrient.severity else existing.severity
                    nutrientByKey[key] = existing.copy(
                        severity = keepSev,
                        recommendedFoods = (existing.recommendedFoods + rule.nutrient.recommendedFoods).distinct()
                    )
                }
            }
        }

        val deficientNutrients = nutrientByKey.values.toList()

        if (detectedSymptoms.isEmpty()) {
            detectedSymptoms.add("음성 기반 증상 진술 (특이 정황 미감지)")
            sufficientNutrients.add(
                SufficientNutrientDetail(
                    name = "종합 필수 영양소",
                    symptomExplanation = "음성 텍스트 진술상 중증 영양 결핍 징후가 직접 발견되지 않았으며, 전반적인 체내 영양 균형 상태가 양호합니다.",
                    role = "항상성 유지 및 대사 원활"
                )
            )
        }

        val advice = if (deficientNutrients.isNotEmpty()) {
            "음성 증상 인식 파싱 결과, 총 ${deficientNutrients.size}가지 영양소 보충이 추천됩니다. ${deficientNutrients.joinToString { it.name }} 관련 식품 섭취를 권장합니다."
        } else {
            "음성 진술상 특이 결핍 징후가 나타나지 않았습니다. 현재 건강한 식단과 밸런스를 계속 유지해 주세요."
        }

        return SymptomAnalysisOutput(
            detectedSymptoms = detectedSymptoms.distinct(),
            deficientNutrients = deficientNutrients,
            sufficientNutrients = sufficientNutrients,
            advice = advice
        )
    }
}
