package com.example.nailnutri

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.nailnutri.analysis.ConjunctivaAnalyzer
import com.example.nailnutri.analysis.KitReader
import com.example.nailnutri.analysis.NailClassifier
import com.example.nailnutri.analysis.NailRoiDetector
import com.example.nailnutri.analysis.PPGAnalyzer
import com.example.nailnutri.analysis.SleepAudioAnalyzer
import com.example.nailnutri.analysis.TFLiteClassifier
import com.example.nailnutri.ui.scan.ImageCaptureProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class OnDeviceSmokeBenchmarkTest {

    companion object {
        private const val TAG = "OnDeviceBench"
    }

    private fun createSyntheticNailPhoto(w: Int = 600, h: Int = 800): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // Finger/skin background
        canvas.drawColor(Color.rgb(210, 170, 145))
        // Nail plate oval in center
        val nailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(225, 160, 168)
        }
        canvas.drawOval(w * 0.25f, h * 0.22f, w * 0.75f, h * 0.76f, nailPaint)
        // Subtle lunula crescent
        val lunulaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(240, 224, 226)
        }
        canvas.drawOval(w * 0.34f, h * 0.62f, w * 0.66f, h * 0.75f, lunulaPaint)
        return bmp
    }

    @Test
    fun benchmarkTwoStageTflitePipelineAndMemory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = createSyntheticNailPhoto()

        // 1. Model loading
        val tLoadStart = SystemClock.elapsedRealtime()
        val roiLoaded = NailRoiDetector.load(context)
        val tRoiLoaded = SystemClock.elapsedRealtime()
        val clsLoaded = TFLiteClassifier.load(context)
        val tClsLoaded = SystemClock.elapsedRealtime()

        Log.i(TAG, "LOAD roiLoaded=$roiLoaded (${tRoiLoaded - tLoadStart}ms) clsLoaded=$clsLoaded (${tClsLoaded - tRoiLoaded}ms) model=${TFLiteClassifier.getLoadedModelPath()}")
        assertTrue("nail_roi_v1.tflite must load on device", roiLoaded)
        assertTrue("model_v3.tflite must load on device", clsLoaded)
        assertEquals("model_v3.tflite", TFLiteClassifier.getLoadedModelPath())

        // 2. Cold & warm ROI detector latency
        val roiColdStart = SystemClock.elapsedRealtime()
        val roiCold = NailRoiDetector.detectAndCrop(context, sample)
        val roiColdMs = SystemClock.elapsedRealtime() - roiColdStart
        if (roiCold.bitmap !== sample && !roiCold.bitmap.isRecycled) roiCold.bitmap.recycle()

        val roiTimes = mutableListOf<Long>()
        repeat(10) {
            val s = SystemClock.elapsedRealtime()
            val r = NailRoiDetector.detectAndCrop(context, sample)
            roiTimes.add(SystemClock.elapsedRealtime() - s)
            if (r.bitmap !== sample && !r.bitmap.isRecycled) r.bitmap.recycle()
        }
        Log.i(TAG, "ROI_LATENCY cold=${roiColdMs}ms warmAvg=${"%.1f".format(roiTimes.average())}ms min=${roiTimes.minOrNull()}ms max=${roiTimes.maxOrNull()}ms areaRatio=${roiCold.areaRatio} fallback=${roiCold.usedFallback}")

        // 3. Cold & warm single classifier latency
        val clsColdStart = SystemClock.elapsedRealtime()
        val clsCold = TFLiteClassifier.classify(sample)
        val clsColdMs = SystemClock.elapsedRealtime() - clsColdStart

        val clsTimes = mutableListOf<Long>()
        repeat(10) {
            val s = SystemClock.elapsedRealtime()
            val preds = TFLiteClassifier.classify(sample)
            clsTimes.add(SystemClock.elapsedRealtime() - s)
            assertTrue("Classifier predictions must be non-empty", preds.isNotEmpty())
        }
        Log.i(TAG, "CLS_SINGLE_LATENCY cold=${clsColdMs}ms warmAvg=${"%.1f".format(clsTimes.average())}ms min=${clsTimes.minOrNull()}ms max=${clsTimes.maxOrNull()}ms top=${clsCold.firstOrNull()}")

        // 4. End-to-end 2-stage pipeline (ROI + 3-crop TTA) latency & memory leak check
        Runtime.getRuntime().gc()
        Thread.sleep(200)
        val nativeBefore = Debug.getNativeHeapAllocatedSize()
        val javaBefore = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()

        val e2eTimes = mutableListOf<Long>()
        repeat(15) {
            val s = SystemClock.elapsedRealtime()
            val result = NailClassifier.classify(sample, "bench.jpg", context, isAlreadyCropped = false)
            e2eTimes.add(SystemClock.elapsedRealtime() - s)
            assertNotNull(result)
            assertFalse("Input sample bitmap must never be recycled by NailClassifier", sample.isRecycled)
        }

        Runtime.getRuntime().gc()
        Thread.sleep(200)
        val nativeAfter = Debug.getNativeHeapAllocatedSize()
        val javaAfter = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val nativeDeltaKb = (nativeAfter - nativeBefore) / 1024.0
        val javaDeltaKb = (javaAfter - javaBefore) / 1024.0

        Log.i(TAG, "E2E_2STAGE_LATENCY avg=${"%.1f".format(e2eTimes.average())}ms min=${e2eTimes.minOrNull()}ms max=${e2eTimes.maxOrNull()}ms")
        Log.i(TAG, "MEMORY_DELTA_15_RUNS nativeDeltaKB=${"%.1f".format(nativeDeltaKb)} javaDeltaKB=${"%.1f".format(javaDeltaKb)} nativeNowMB=${"%.2f".format(nativeAfter / 1048576.0)}")

        // Cleanup
        sample.recycle()
        NailRoiDetector.release()
        TFLiteClassifier.release()
    }

    @Test
    fun smokeCheckOnDeviceQualityAndSensorGuards() {
        // Glare (> 0.18) check
        val glareBmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        glareBmp.eraseColor(Color.rgb(252, 250, 250))
        val glareRatio = ImageCaptureProcessor.computeSpecularGlareRatio(glareBmp)
        assertTrue("All-glare bitmap must exceed 0.18 glare threshold, got $glareRatio", glareRatio > 0.18)
        glareBmp.recycle()

        // Blur (< 6.0) check
        val flatBmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        flatBmp.eraseColor(Color.rgb(180, 140, 140))
        val sharpness = ImageCaptureProcessor.computeSharpnessScore(flatBmp)
        assertTrue("Flat blurry bitmap must have sharpness < 6.0, got $sharpness", sharpness < 6.0)
        flatBmp.recycle()

        // KitReader guide crop + single-pixel speckle rejection
        val kitBmp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        kitBmp.eraseColor(Color.rgb(230, 230, 230))
        kitBmp.setPixel(200, 200, Color.rgb(10, 10, 10))
        val croppedKit = KitReader.cropGuideRegion(kitBmp)
        val kitRes = KitReader.readKit(croppedKit, "kit_speckle.png")
        assertTrue("Single-pixel speckle must not pass as valid C-line: ${kitRes.symptoms}", kitRes.deficientNutrients.isEmpty())
        if (croppedKit !== kitBmp) croppedKit.recycle()
        kitBmp.recycle()

        // ConjunctivaAnalyzer overexposure / glare rejection
        val brightEye = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        brightEye.eraseColor(Color.rgb(250, 250, 250))
        val eyeRes = ConjunctivaAnalyzer.analyze(brightEye, "glare_eye.png")
        assertTrue("Overexposed conjunctiva frame must be rejected: ${eyeRes.symptoms}", eyeRes.deficientNutrients.isEmpty())
        brightEye.recycle()

        // PPGAnalyzer noisy signal rejection (SQI < 0.35)
        val rng = Random(7)
        val noise = DoubleArray(900) { rng.nextDouble(-2.0, 2.0) }
        val ts = LongArray(900) { it * 33L }
        val ppgRes = PPGAnalyzer.analyzePPG(noise, ts, "noise_30s.png")
        assertTrue("30s noisy PPG must trigger low SQI retry: ${ppgRes.symptoms}", ppgRes.symptoms.any { it.contains("신호 품질 부족") })

        // SleepAudioAnalyzer 15s silence rejection
        val silence = ShortArray(16000 * 15)
        val sleepRes = SleepAudioAnalyzer.analyzeAudioBuffer(silence, "silence_15s.wav", sampleRate = 16000)
        assertTrue("15s silence must not flag apnea/snoring: ${sleepRes.deficientNutrients}", sleepRes.deficientNutrients.isEmpty())

        Log.i(TAG, "SMOKE_GUARDS glareRatio=${"%.3f".format(glareRatio)} sharpness=${"%.2f".format(sharpness)} kit=${kitRes.symptoms} eye=${eyeRes.symptoms} ppg=${ppgRes.symptoms}")
    }
}
