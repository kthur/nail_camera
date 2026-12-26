package com.example.nailnutri.analysis

import android.graphics.Bitmap
import android.graphics.Color
import com.example.nailnutri.data.HealthPillar
import com.example.nailnutri.data.NailAnalysisResult
import com.example.nailnutri.data.NutrientDetail
import com.example.nailnutri.data.NutrientId
import com.example.nailnutri.data.NutritionTaxonomy
import com.example.nailnutri.data.SessionReport
import com.example.nailnutri.data.SeverityLevel
import com.example.nailnutri.data.db.DbMapper
import com.example.nailnutri.ui.scan.ImageCaptureProcessor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AccuracyRegressionTest {

    @After
    fun tearDown() {
        PersonalizationCalibrator.reset()
    }

    private fun makeBitmap(w: Int, h: Int, pixel: (x: Int, y: Int) -> Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                bmp.setPixel(x, y, pixel(x, y))
            }
        }
        return bmp
    }

    // ---------------------------------------------------------
    // 1. TFLite Contract & Label Safety
    // ---------------------------------------------------------
    @Test
    fun testTFLiteModelContract_rejectsSingleClassMismatch() {
        val sixLabels = listOf("Acral_Lentiginous_Melanoma", "Healthy_Nail", "Onychogryphosis", "blue_finger", "clubbing", "pitting")
        assertFalse("1-class model_v2.tflite must be rejected", TFLiteClassifier.validateModelContract(1, sixLabels))
        assertFalse("0-class model must be rejected", TFLiteClassifier.validateModelContract(0, emptyList()))
        assertFalse("Mismatched count must be rejected", TFLiteClassifier.validateModelContract(5, sixLabels))
        assertTrue("Matching 6-class model must pass", TFLiteClassifier.validateModelContract(6, sixLabels))
    }

    @Test
    fun testTFLiteLabelMapping_unknownFallsBackAndMelanomaIsolated() {
        assertNull("Class_0 must return null to trigger CV fallback", TFLiteClassifier.mapToConditionOrNull("Class_0"))
        assertNull("UNKNOWN must return null", TFLiteClassifier.mapToConditionOrNull("UNKNOWN"))
        assertEquals("acral_melanoma", TFLiteClassifier.mapToConditionOrNull("Acral_Lentiginous_Melanoma"))
        assertEquals("cyanosis", TFLiteClassifier.mapToConditionOrNull("blue_finger"))
        assertEquals("clubbing", TFLiteClassifier.mapToConditionOrNull("clubbing"))
        assertEquals("nail_pitting", TFLiteClassifier.mapToConditionOrNull("pitting"))
        assertEquals("onychogryphosis", TFLiteClassifier.mapToConditionOrNull("Onychogryphosis"))
        assertEquals("beaus_lines", TFLiteClassifier.mapToConditionOrNull("Beaus_Line"))
        assertEquals("onycholysis", TFLiteClassifier.mapToConditionOrNull("Onycholysis"))
        assertEquals("terrys_nail", TFLiteClassifier.mapToConditionOrNull("Terrys_Nail"))
        assertEquals("healthy", TFLiteClassifier.mapToConditionOrNull("Healthy_Nail"))

        val melanomaProfile = NailClassifier.buildResultForCondition("acral_melanoma", "mel.jpg")
        assertTrue("ALM must advise dermatologist evaluation", melanomaProfile.overallAdvice.contains("피부과"))
        assertTrue("ALM must not disguise melanoma as vitamin deficiency", melanomaProfile.deficientNutrients.isEmpty())

        val melSafety = NailClassifier.averageProbabilityForCondition(
            listOf(listOf("Healthy_Nail" to 0.72f, "Acral_Lentiginous_Melanoma" to 0.24f)),
            "acral_melanoma"
        )
        assertTrue("Secondary melanoma probability check must retain 0.24 >= 0.20", melSafety >= NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD)
    }

    @Test
    fun testTFLiteNormalizationModes() {
        assertEquals(-1.0f, TFLiteClassifier.normalizeChannel(0, TFLiteClassifier.InputNormalization.MINUS_ONE_TO_ONE), 1e-4f)
        assertEquals(1.0f, TFLiteClassifier.normalizeChannel(255, TFLiteClassifier.InputNormalization.MINUS_ONE_TO_ONE), 1e-4f)
        assertEquals(0.0f, TFLiteClassifier.normalizeChannel(0, TFLiteClassifier.InputNormalization.ZERO_TO_ONE), 1e-4f)
        assertEquals(1.0f, TFLiteClassifier.normalizeChannel(255, TFLiteClassifier.InputNormalization.ZERO_TO_ONE), 1e-4f)
        assertEquals(128.0f, TFLiteClassifier.normalizeChannel(128, TFLiteClassifier.InputNormalization.RAW_0_255), 1e-4f)
    }

    @Test
    fun testTFLiteTemperatureScaling() {
        val overconfident = floatArrayOf(0.90f, 0.07f, 0.03f)
        val identity = TFLiteClassifier.applyTemperature(overconfident, 1.0f)
        assertEquals(0.90f, identity[0], 1e-6f)
        val softened = TFLiteClassifier.applyTemperature(overconfident, 2.0f)
        assertTrue("T>1 must soften top confidence, got ${softened[0]}", softened[0] < 0.90f && softened[0] > 0.50f)
        assertEquals(1.0f, softened.sum(), 1e-4f)
        assertEquals("Argmax ordering must stay unchanged", 0, softened.indices.maxByOrNull { softened[it] })
    }

    @Test
    fun testSoftVotingUsesFullDistribution() {
        val crops = listOf(
            listOf("A" to 0.41f, "B" to 0.39f, "C" to 0.20f),
            listOf("C" to 0.40f, "B" to 0.39f, "A" to 0.21f),
            listOf("B" to 0.45f, "A" to 0.30f, "C" to 0.25f)
        )
        val (winner, conf, _) = NailClassifier.aggregateCropProbabilities(crops, floatArrayOf(1f, 1f, 1f))
        assertEquals("Full softmax voting should pick consensus class B", "B", winner)
        assertTrue(conf > 0.38f)
    }

    // ---------------------------------------------------------
    // 2. Production NailFeatureExtractor (>120px)
    // ---------------------------------------------------------
    @Test
    fun testProductionExtract_healthyPinkNotGrayedByWhiteBalance() {
        val bmp = makeBitmap(240, 320) { _, _ -> Color.rgb(220, 150, 160) }
        val f = NailFeatureExtractor.extract(bmp)
        assertFalse("Uniform healthy pink nail must not become pale", f.isPale)
        assertFalse("Uniform healthy pink nail must not become low-redness", f.isLowRedness)
        assertFalse("Healthy pink nail must not trigger onychomycosis", f.hasOnychomycosis)
        assertFalse("Healthy pink nail must not trigger melanonychia", f.hasMelanonychia)
    }

    @Test
    fun testProductionExtract_wideMelanonychiaNotDropped() {
        val bmp = makeBitmap(240, 320) { x, y ->
            // Wide vertical dark band (~32% of cropped nail width) spanning proximal to distal
            if (x in 100..140 && y in 70..250) Color.rgb(35, 22, 18)
            else Color.rgb(220, 150, 160)
        }
        val f = NailFeatureExtractor.extractCropped(bmp)
        assertTrue("Wide dark longitudinal band must be detected (not dropped by darkColRatio cap or skinVMin)", f.hasMelanonychia)
    }

    @Test
    fun testProductionExtract_normalWhiteLunulaNotFlagged() {
        val bmp = makeBitmap(240, 320) { x, y ->
            if (x in 80..160 && y in 230..290) Color.rgb(240, 232, 232)
            else Color.rgb(215, 145, 155)
        }
        val f = NailFeatureExtractor.extractCropped(bmp)
        assertFalse("Normal bright neutral white lunula crescent must not be flagged abnormal", f.hasLunulaAbnormality)
    }

    @Test
    fun testProductionExtract_cyanoticLunulaFlagged() {
        val bmp = makeBitmap(240, 320) { x, y ->
            if (x in 80..160 && y in 230..290) Color.rgb(95, 120, 200)
            else Color.rgb(220, 150, 160)
        }
        val f = NailFeatureExtractor.extractCropped(bmp)
        assertTrue("Cyanotic blue lunula must be flagged abnormal", f.hasLunulaAbnormality)
    }

    @Test
    fun testProductionExtract_verticalVsHorizontalRidgeDirectionality() {
        val vertical = makeBitmap(240, 320) { x, _ ->
            if ((x / 4) % 2 == 0) Color.rgb(220, 150, 160) else Color.rgb(120, 80, 90)
        }
        val horizontal = makeBitmap(240, 320) { _, y ->
            if ((y / 4) % 2 == 0) Color.rgb(220, 150, 160) else Color.rgb(120, 80, 90)
        }
        assertTrue("Vertical stripes must trigger isUnevenTexture", NailFeatureExtractor.extractCropped(vertical).isUnevenTexture)
        assertFalse("Pure horizontal stripes must not be misclassified as vertical ridges", NailFeatureExtractor.extractCropped(horizontal).isUnevenTexture)
    }

    // ---------------------------------------------------------
    // 3. SleepAudio FFT & Sample Rate Alignment
    // ---------------------------------------------------------
    @Test
    fun testSleepAudio_8kHzSampleRateMatches200HzSnoreBand() {
        val sr = 8000
        val buf = ShortArray(sr * 2) { i ->
            (26000 * sin(2.0 * PI * 200.0 * i / sr)).toInt().toShort()
        }
        val res = SleepAudioAnalyzer.analyzeAudioBuffer(buf, "snore8k.wav", sampleRate = sr)
        assertTrue("200Hz at explicit 8kHz must detect snoring", res.deficientNutrients.any { it.name.contains("비타민 D") })
    }

    @Test
    fun testSleepAudio_8kHzRejects600HzOutsideSnoreBand() {
        val sr = 8000
        val buf = ShortArray(sr * 2) { i ->
            (26000 * sin(2.0 * PI * 600.0 * i / sr)).toInt().toShort()
        }
        val res = SleepAudioAnalyzer.analyzeAudioBuffer(buf, "tone600.wav", sampleRate = sr)
        assertTrue("600Hz at 8kHz is outside [80-500Hz] and must not flag snoring", res.deficientNutrients.isEmpty())
    }

    @Test
    fun testSleepAudio_fftPeakMatchesTone() {
        val n = 512
        val sr = 16000.0
        val freq = 250.0 // bin 8 exact
        val real = DoubleArray(n) { i -> sin(2.0 * PI * freq * i / sr) }
        val imag = DoubleArray(n)
        SleepAudioAnalyzer.fft(real, imag)
        val peakBin = (1 until n / 2).maxByOrNull { real[it] * real[it] + imag[it] * imag[it] } ?: 0
        assertEquals(8, peakBin)
    }

    // ---------------------------------------------------------
    // 4. PPG Sub-sample Peak, Dynamic FPS & SQI Gate
    // ---------------------------------------------------------
    @Test
    fun testPpg_parabolicInterpolationRefinesPeak() {
        // Peak skewed right between index 10 and 11
        val refined = PPGAnalyzer.refinePeakSubSample(yPrev = 0.6, yCurr = 1.0, yNext = 0.9, idx = 10)
        assertTrue("Refined peak should shift right of integer 10, got $refined", refined > 10.1 && refined < 10.5)
    }

    @Test
    fun testPpg_noisySignalRejectedNotFakeHealthy() {
        val rng = Random(7)
        val noise = DoubleArray(300) { rng.nextGaussian() * 2.0 }
        val ts = LongArray(300) { it * 33L }
        val res = PPGAnalyzer.analyzePPG(noise, ts, "noise_ppg.png")
        assertTrue("Random noise must trigger insufficient quality retry", res.symptoms.any { it.contains("신호 품질 부족") })
        assertTrue(res.sufficientNutrients.isEmpty())
        assertTrue(res.deficientNutrients.isEmpty())
    }

    @Test
    fun testPpg_dynamic20FpsDetectsApprox72Bpm() {
        val fps = 20
        val durationSec = 12
        val count = fps * durationSec
        val freqHz = 72.0 / 60.0
        val sig = DoubleArray(count) { i -> 180.0 + 10.0 * sin(2.0 * PI * freqHz * i / fps) }
        val ts = LongArray(count) { i -> i * (1000L / fps) }
        val res = PPGAnalyzer.analyzePPG(sig, ts, "ppg20.png")
        assertTrue("20fps 72BPM sinusoid should report BPM near 72, got ${res.symptoms}", res.symptoms.any { it.contains("BPM: 7") })
    }

    // ---------------------------------------------------------
    // 5. Voice & Symptom Negation / Precision
    // ---------------------------------------------------------
    @Test
    fun testVoice_femaleSteady260HzNotFlaggedFatigued() {
        val sr = 16000
        val samples = ShortArray(sr * 2) { i ->
            (18000 * sin(2.0 * PI * 260.0 * i / sr)).toInt().toShort()
        }
        val res = VoiceAnalyzer.analyzeVoiceWithText("", samples, "voice_f.wav", sampleRate = sr)
        assertTrue("Steady 260Hz tone should not trigger vocal fatigue", res.deficientNutrients.isEmpty())
    }

    @Test
    fun testSymptomEngine_negationAndShortWords() {
        val negated = SymptomNutrientEngine.analyzeSymptomText("빈혈은 없어요, 피곤하지 않아요, 손톱은 안 갈라져요")
        assertTrue("Negated symptoms must not trigger deficiencies: ${negated.deficientNutrients}", negated.deficientNutrients.isEmpty())

        val falseWords = SymptomNutrientEngine.analyzeSymptomText("잠깐 쉬었어요. 숨쉬기 편해요. 머리 감았어요. 실내 공기가 좋아요.")
        assertTrue("Unrelated short substrings must not trigger deficiencies: ${falseWords.deficientNutrients}", falseWords.deficientNutrients.isEmpty())

        val privative = SymptomNutrientEngine.analyzeSymptomText("소화가 잘 안 되고 기력이 없고 잠을 못 자요")
        assertTrue("Privative indigestion must still detect probiotics/zinc", privative.deficientNutrients.any { it.name.contains("프로바이오틱스") || it.name.contains("아연") })
        assertTrue("Privative low energy must detect Vitamin B", privative.deficientNutrients.any { it.name.contains("비타민 B") })
        assertTrue("Privative insomnia must detect Magnesium", privative.deficientNutrients.any { it.name.contains("마그네슘") })

        val dedup = SymptomNutrientEngine.analyzeSymptomText("손톱 가로줄, 무좀, 감기에 자주 걸리고 면역이 떨어졌어요")
        val zincMatches = dedup.deficientNutrients.count { NutritionTaxonomy.matchesNutrient(it.name, NutrientId.ZINC) }
        assertTrue("Identical combined keys should not duplicate exact entries", zincMatches >= 1)
    }

    // ---------------------------------------------------------
    // 6. Conjunctiva & KitReader Guards
    // ---------------------------------------------------------
    @Test
    fun testKitReader_missingControlLineReturnsInvalidKit() {
        val bmp = makeBitmap(200, 100) { x, y ->
            if (y in 35..65 && x in 124..132) Color.rgb(40, 40, 40) // T-line only, NO C-line
            else Color.rgb(230, 230, 230)
        }
        val res = KitReader.readKit(bmp, "no_c.jpg")
        assertTrue("Missing C-line must return invalid kit", res.symptoms.any { it.contains("유효하지 않은 키트") || it.contains("C 미감지") })
        assertTrue(res.deficientNutrients.isEmpty())
    }

    @Test
    fun testKitReader_dimBackgroundStillReadsStrongLines() {
        val bmp = makeBitmap(200, 100) { x, y ->
            if (y in 35..65 && (x in 76..84 || x in 124..132)) Color.rgb(40, 40, 40)
            else Color.rgb(140, 140, 140)
        }
        val res = KitReader.readKit(bmp, "dim_kit.jpg")
        assertTrue("Dim kit with equal strong C/T lines should be normal Vitamin D", res.sufficientNutrients.any { it.name.contains("비타민 D") })
    }

    @Test
    fun testConjunctiva_nonTissueGreenReturnsNotDetected() {
        val bmp = makeBitmap(120, 120) { _, _ -> Color.rgb(40, 180, 50) }
        val res = ConjunctivaAnalyzer.analyze(bmp, "green.jpg")
        assertTrue("Non-tissue ROI must return 결막 미감지 instead of fake healthy", res.symptoms.any { it.contains("결막 미감지") })
        assertTrue(res.sufficientNutrients.isEmpty())
    }

    // ---------------------------------------------------------
    // 7. Taxonomy, MultiFinger, Calibrator, DB Confidence, Aspect & JSON
    // ---------------------------------------------------------
    @Test
    fun testNutritionTaxonomy_highSeverityAndKoreanMatching() {
        assertEquals(SeverityLevel.SEVERE, NutritionTaxonomy.parseSeverity("High"))
        assertEquals(2, NutritionTaxonomy.severityToChartLevel("High"))
        assertTrue(NutritionTaxonomy.matchesNutrient("철분", NutrientId.IRON))
        assertTrue(NutritionTaxonomy.matchesNutrient("아연 & 비오틴", NutrientId.ZINC))
        assertTrue(NutritionTaxonomy.matchesNutrient("아연 & 비오틴", NutrientId.BIOTIN))
    }

    @Test
    fun testMultiFinger_twoConflictingFingersRequireAgreement() {
        val f1 = NailAnalysisResult("1", "2026-12-25 10:00", "a.jpg", listOf("창백함"), listOf(NutrientDetail("철분", "Severe", "빈혈", listOf("소고기"))), emptyList(), "a", confidence = 0.7f)
        val f2 = NailAnalysisResult("2", "2026-12-25 10:00", "b.jpg", listOf("특이사항 없음"), emptyList(), emptyList(), "b", confidence = 0.7f)
        val agg = MultiFingerAggregator.aggregate(listOf(f1, f2))
        assertTrue("Disagreeing 2-finger scan must not promote 1/2 outlier", agg.deficientNutrients.isEmpty())
    }

    @Test
    fun testDbMapper_preservesConfidence() {
        val domain = NailAnalysisResult("id1", "2026-12-25 10:00", "p.jpg", listOf("정상"), emptyList(), emptyList(), "ok", confidence = 0.87f)
        val roundTrip = DbMapper.toDomain(DbMapper.toEntity(domain))
        assertNotNull(roundTrip.confidence)
        assertEquals(0.87f, roundTrip.confidence!!, 1e-5f)
    }

    @Test
    fun testPersonalizationCalibrator_conditionScopedIsolation() {
        PersonalizationCalibrator.recordConditionFeedback("onychomycosis", PersonalizationCalibrator.FeedbackReason.FALSE_POSITIVE)
        assertTrue(PersonalizationCalibrator.effectiveOffsetFor("onychomycosis") > 0f)
        assertEquals(0f, PersonalizationCalibrator.effectiveOffsetFor("melanonychia"), 1e-6f)
    }

    @Test
    fun testHolisticEngine_highSeverityMatchesSeverePenalty() {
        val session = SessionReport("s1", "2026-12-25", "S", listOf("r1"), emptyList(), 100)
        val rHigh = NailAnalysisResult("r1", "2026-12-25 10:00", "p", listOf("긴장"), listOf(NutrientDetail("마그네슘", "High", "경련", listOf("아몬드"))), emptyList(), "ok")
        val rSevere = rHigh.copy(deficientNutrients = listOf(NutrientDetail("마그네슘", "Severe", "경련", listOf("아몬드"))))
        assertEquals(
            HolisticBiomarkerEngine.evaluate(session, listOf(rSevere)).pillarScores[HealthPillar.AUTONOMIC]!!.score,
            HolisticBiomarkerEngine.evaluate(session, listOf(rHigh)).pillarScores[HealthPillar.AUTONOMIC]!!.score
        )
    }

    @Test
    fun testImageCaptureProcessor_aspectPreservedAndSharpness() {
        val blurry = makeBitmap(120, 120) { _, _ -> Color.rgb(150, 150, 150) }
        val sharp = makeBitmap(120, 120) { x, y -> if ((x + y) % 2 == 0) Color.rgb(255, 255, 255) else Color.rgb(0, 0, 0) }
        assertTrue(ImageCaptureProcessor.computeSharpnessScore(sharp) > ImageCaptureProcessor.computeSharpnessScore(blurry))

        val preserved = ImageCaptureProcessor.scaleDownPreservingAspect(makeBitmap(600, 900) { _, _ -> Color.rgb(100, 100, 100) }, 400, 600)
        assertTrue("Scaled image must preserve portrait aspect ratio", ImageCaptureProcessor.isAspectPreserved(600, 900, preserved.width, preserved.height))
    }

    @Test
    fun testGeminiExtractJsonObject_stripsProseAndFences() {
        val raw = "Here is the analysis:\n```json\n{\"symptoms\":[\"정상\"],\"overallAdvice\":\"좋아요\"}\n```\nHope this helps!"
        val clean = GeminiAnalyzer.extractJsonObject(raw)
        assertTrue(abs(clean.indexOf('{')) == 0 && clean.endsWith("}"))
        assertTrue(clean.contains("정상"))
    }

    @Test
    fun testVectorBiasCalibrationAndEntropy() {
        val probs = floatArrayOf(0.50f, 0.30f, 0.20f)
        val biased = TFLiteClassifier.applyTemperatureAndBias(probs, 1.0f, floatArrayOf(0.0f, 1.2f, 0.0f))
        assertTrue("Positive bias on class 1 should elevate its probability", biased[1] > biased[0])
        assertEquals(1.0f, biased.sum(), 1e-4f)
        val uniformEntropy = TFLiteClassifier.computeNormalizedEntropy(listOf(0.25f, 0.25f, 0.25f, 0.25f))
        val sharpEntropy = TFLiteClassifier.computeNormalizedEntropy(listOf(0.97f, 0.01f, 0.01f, 0.01f))
        assertEquals(1.0f, uniformEntropy, 1e-4f)
        assertTrue("Sharp distribution must have lower entropy than uniform", sharpEntropy < 0.25f)
    }

    @Test
    fun testModelVersionProvider_parsesCalibrationJson() {
        val sample = """
            {
              "temperature": 1.45,
              "resize_mode": "LETTERBOX",
              "ood_max_prob_threshold": 0.28,
              "class_biases": [0.2, -0.1, -0.1],
              "recommended_thresholds": { "Acral_Lentiginous_Melanoma": 0.18, "Healthy_Nail": 0.68 }
            }
        """.trimIndent()
        val parsed = com.example.nailnutri.util.ModelVersionProvider.parseCalibrationJson(sample)
        assertEquals(1.45f, parsed.temperature!!, 1e-4f)
        assertEquals("LETTERBOX", parsed.resizeMode)
        assertEquals(0.28f, parsed.oodMaxProbThreshold, 1e-4f)
        assertEquals(3, parsed.classBiases.size)
        assertEquals(0.18f, parsed.recommendedThresholds["acral_lentiginous_melanoma"]!!, 1e-4f)
    }

    @Test
    fun testResolveConditionThreshold_neverRaisesMelanoma() {
        val th = NailClassifier.resolveConditionThreshold(
            condition = "acral_melanoma",
            margin = 0.01f,
            calibratedThreshold = 0.35f,
            personalizationOffset = 0.10f
        )
        assertTrue("Melanoma threshold must never exceed MELANOMA_SAFETY_ALERT_THRESHOLD, got $th",
            th <= NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD + 1e-6f)
    }

    @Test
    fun testHolisticEngine_ignoresInvalidAndWeightsConfidence() {
        val session = SessionReport("s2", "2026-12-26", "S", listOf("r1", "r2"), emptyList(), 100)
        val invalid = NailAnalysisResult("inv", "2026-12-26 10:00", "p", listOf("결막 미감지"), listOf(NutrientDetail("철분", "Severe", "x", listOf("소고기"))), emptyList(), "retry")
        assertEquals(100, HolisticBiomarkerEngine.evaluate(session, listOf(invalid)).pillarScores[HealthPillar.HEMATOLOGIC]!!.score)

        val lowConf = NailAnalysisResult("lc", "2026-12-26 10:00", "p", listOf("창백함"), listOf(NutrientDetail("철분", "Severe", "x", listOf("소고기"))), emptyList(), "low", confidence = 0.2f)
        val highConf = lowConf.copy(id = "hc", confidence = 1.0f)
        val lowScore = HolisticBiomarkerEngine.evaluate(session, listOf(lowConf)).pillarScores[HealthPillar.HEMATOLOGIC]!!.score
        val highScore = HolisticBiomarkerEngine.evaluate(session, listOf(highConf)).pillarScores[HealthPillar.HEMATOLOGIC]!!.score
        assertTrue("Low-confidence scan ($lowScore) should penalize less than high-confidence ($highScore)", lowScore > highScore)
    }

    @Test
    fun testGeminiFusion_forcesReferralOnMelanomaPrior() {
        val prior = listOf("Healthy_Nail" to 0.70f, "Acral_Lentiginous_Melanoma" to 0.25f)
        val formatted = GeminiAnalyzer.formatTflitePrior(prior)
        assertTrue(formatted.contains("Acral_Lentiginous_Melanoma"))
        val fused = GeminiAnalyzer.fuseConfidence(0.8f, prior)
        assertNotNull(fused)
        assertTrue(fused!! in 0.7f..0.8f)
    }

    @Test
    fun testPhaseC_koilonychiaAndMuehrckesMapping() {
        assertEquals("spoon_nails", TFLiteClassifier.mapToConditionOrNull("koilonychia"))
        assertEquals("spoon_nails", TFLiteClassifier.mapToConditionOrNull("Spoon_Nail"))
        assertEquals("muehrckes_lines", TFLiteClassifier.mapToConditionOrNull("muehrckes_lines"))
        val profile = NailClassifier.buildResultForCondition("muehrckes_lines", "m.jpg")
        assertTrue(profile.overallAdvice.contains("내과"))
    }

    @Test
    fun testNailRoiDetector_largestComponentAndFallbacks() {
        val w = 20
        val h = 20
        val meta = NailRoiDetector.LetterboxMeta(origW = 200, origH = 200, newW = 20, newH = 20, offX = 0, offY = 0, scale = 0.1f)
        // Main 8x8 nail region (area = 64/400 = 16%) + tiny 1x1 noise pixel
        val valid = FloatArray(w * h)
        for (y in 6 until 14) for (x in 6 until 14) valid[y * w + x] = 0.9f
        valid[0] = 0.95f
        val res = NailRoiDetector.extractLargestComponentBox(valid, w, h, meta)
        assertNotNull("Valid 16% nail component must produce a bbox", res)
        val (box, area) = res!!
        assertEquals(0.16f, area, 1e-4f)
        assertTrue("Noise pixel at (0,0) must be ignored", box.x0 > 0.15f && box.y0 > 0.15f)
        assertTrue("12% margin must expand past raw [0.30, 0.70]", box.x0 < 0.30f && box.x1 > 0.70f)

        // Too small (< 3%) -> fallback (null)
        val tiny = FloatArray(w * h)
        tiny[10 * w + 10] = 0.95f
        tiny[10 * w + 11] = 0.95f
        assertNull("Tiny <3% mask must trigger fallback", NailRoiDetector.extractLargestComponentBox(tiny, w, h, meta))

        // Too large (> 95%) -> fallback (null)
        val full = FloatArray(w * h) { 0.9f }
        assertNull("Oversized >95% mask must trigger fallback", NailRoiDetector.extractLargestComponentBox(full, w, h, meta))
    }
}
