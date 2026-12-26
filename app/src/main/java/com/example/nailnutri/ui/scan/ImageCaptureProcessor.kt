package com.example.nailnutri.ui.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs

data class ProcessedCapture(
    val bitmap: Bitmap,
    val savedFile: File,
    val selectedIndex: Int,
    val sharpnessScore: Double,
    val averageLuma: Double,
    val isBlurry: Boolean,
    val isExposurePoor: Boolean,
    val specularGlareRatio: Double = 0.0,
    val isGlareSevere: Boolean = false,
    val isSeverelyBlurry: Boolean = false
)

object ImageCaptureProcessor {

    // Shared guide ratios matching CameraOverlay so UI guide and crop ROI align 1:1
    const val GUIDE_WIDTH_RATIO = 0.50f
    const val GUIDE_HEIGHT_TO_WIDTH_RATIO = 1.50f
    private const val MAX_ANALYSIS_WIDTH = 900
    private const val MAX_ANALYSIS_HEIGHT = 1350
    private const val MIN_SHARPNESS_THRESHOLD = 18.0
    private const val SEVERE_BLUR_THRESHOLD = 6.0
    private const val MIN_LUMA_THRESHOLD = 35.0
    private const val MAX_LUMA_THRESHOLD = 235.0
    private const val MAX_SPECULAR_GLARE_RATIO = 0.18

    suspend fun captureImageAsync(
        imageCapture: ImageCapture,
        context: Context,
        executor: Executor,
        index: Int
    ): File = suspendCoroutine { continuation ->
        val outputDirectory = context.cacheDir
        val photoFile = File(
            outputDirectory,
            "nail_capture_${System.currentTimeMillis()}_$index.jpg"
        )
        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()

        imageCapture.takePicture(
            outputOptions,
            executor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    continuation.resume(photoFile)
                }

                override fun onError(exception: ImageCaptureException) {
                    continuation.resumeWithException(exception)
                }
            }
        )
    }

    fun captureImage(
        imageCapture: ImageCapture,
        context: Context,
        executor: Executor,
        onSuccess: (File) -> Unit,
        onError: (ImageCaptureException) -> Unit
    ) {
        val photoFile = File(
            context.cacheDir,
            "nail_${System.currentTimeMillis()}.jpg"
        )
        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()

        imageCapture.takePicture(
            outputOptions,
            executor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    onSuccess(photoFile)
                }

                override fun onError(exception: ImageCaptureException) {
                    onError(exception)
                }
            }
        )
    }

    /**
     * Legacy entry point retained for callers expecting a single Bitmap.
     * Selects the sharpest undistorted portrait frame instead of ghosting unaligned bursts.
     */
    suspend fun processBurstCaptures(files: List<File>): Bitmap =
        processBurstCapturesBestFrame(files).bitmap

    /**
     * Decodes burst frames with high enough resolution for ridges/Beau's lines/Gemini,
     * applies full EXIF orientation (including mirror/transpose), crops once matching CameraOverlay,
     * selects the sharpest frame by Laplacian variance (avoiding motion-blur ghosting from raw averaging),
     * and persists the exact cropped frame so AnalysisResultScreen overlays align 1:1.
     */
    suspend fun processBurstCapturesBestFrame(files: List<File>): ProcessedCapture =
        withContext(Dispatchers.Default) {
            data class Candidate(
                val bitmap: Bitmap,
                val file: File,
                val origIndex: Int,
                val sharpness: Double,
                val luma: Double,
                val glareRatio: Double
            )

            val candidates = mutableListOf<Candidate>()
            for ((idx, file) in files.withIndex()) {
                val decoded = decodeRotatedAndDownsampled(file.absolutePath, targetMaxDim = 1600) ?: continue
                val cropped = cropNailRegion(decoded)
                if (cropped !== decoded) decoded.recycle()

                // Preserve native portrait aspect ratio without ever squashing 3:4 -> 4:3
                val preserved = scaleDownPreservingAspect(cropped, MAX_ANALYSIS_WIDTH, MAX_ANALYSIS_HEIGHT)
                if (preserved !== cropped) cropped.recycle()

                val sharpness = computeSharpnessScore(preserved)
                val luma = computeAverageLuma(preserved)
                val glareRatio = computeSpecularGlareRatio(preserved)
                candidates.add(Candidate(preserved, file, idx, sharpness, luma, glareRatio))
            }

            if (candidates.isEmpty()) {
                throw Exception("이미지 디코딩에 실패했습니다. 다시 시도해 주세요.")
            }

            // Pick the sharpest frame with acceptable exposure and low glare; fall back gracefully
            val qualityOk = candidates.filter {
                it.luma in MIN_LUMA_THRESHOLD..MAX_LUMA_THRESHOLD && it.glareRatio <= MAX_SPECULAR_GLARE_RATIO
            }
            val exposureOk = if (qualityOk.isNotEmpty()) qualityOk else candidates.filter {
                it.luma in MIN_LUMA_THRESHOLD..MAX_LUMA_THRESHOLD
            }
            val best = (if (exposureOk.isNotEmpty()) exposureOk else candidates).maxByOrNull { it.sharpness }
                ?: candidates.first()

            for (c in candidates) {
                if (c !== best) c.bitmap.recycle()
            }

            // Save rotated + cropped image so AnalysisResultScreen shares the exact coordinate space
            val processedFile = File(best.file.parentFile, "nail_processed_${System.currentTimeMillis()}.jpg")
            val finalFile = if (saveBitmapAsJpeg(best.bitmap, processedFile)) {
                processedFile
            } else {
                best.file
            }

            ProcessedCapture(
                bitmap = best.bitmap,
                savedFile = finalFile,
                selectedIndex = best.origIndex,
                sharpnessScore = best.sharpness,
                averageLuma = best.luma,
                isBlurry = best.sharpness < MIN_SHARPNESS_THRESHOLD,
                isExposurePoor = best.luma !in MIN_LUMA_THRESHOLD..MAX_LUMA_THRESHOLD,
                specularGlareRatio = best.glareRatio,
                isGlareSevere = best.glareRatio > MAX_SPECULAR_GLARE_RATIO,
                isSeverelyBlurry = best.sharpness < SEVERE_BLUR_THRESHOLD
            )
        }

    fun decodeRotatedAndDownsampled(path: String, targetMaxDim: Int = 1600): Bitmap? {
        return try {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, boundsOptions)
            val maxDim = maxOf(boundsOptions.outWidth, boundsOptions.outHeight)
            if (maxDim <= 0) return null

            var sampleSize = 1
            while (maxDim / (sampleSize * 2) >= targetMaxDim) {
                sampleSize *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBitmap = BitmapFactory.decodeFile(path, decodeOptions) ?: return null
            val rotated = rotateBitmapIfRequired(rawBitmap, path)
            if (rotated !== rawBitmap) rawBitmap.recycle()
            rotated
        } catch (_: Throwable) {
            null
        }
    }

    fun scaleDownPreservingAspect(bitmap: Bitmap, maxW: Int, maxH: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || (w <= maxW && h <= maxH)) return bitmap
        val scale = minOf(maxW.toFloat() / w, maxH.toFloat() / h)
        val newW = (w * scale).toInt().coerceAtLeast(1)
        val newH = (h * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    /**
     * Variance of the 4-neighbor discrete Laplacian on luminance (higher = sharper).
     */
    fun computeSharpnessScore(bitmap: Bitmap): Double {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 6 || h < 6) return 0.0

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val step = maxOf(1, minOf(w, h) / 120)

        var sum = 0.0
        var sumSq = 0.0
        var count = 0

        var y = step
        while (y < h - step) {
            var x = step
            while (x < w - step) {
                val c = luma(pixels[y * w + x])
                val l = luma(pixels[y * w + (x - step)])
                val r = luma(pixels[y * w + (x + step)])
                val u = luma(pixels[(y - step) * w + x])
                val d = luma(pixels[(y + step) * w + x])
                val lap = l + r + u + d - 4.0 * c
                sum += lap
                sumSq += lap * lap
                count++
                x += step
            }
            y += step
        }

        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSq / count) - (mean * mean)
    }

    fun computeAverageLuma(bitmap: Bitmap): Double {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0.0
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val step = maxOf(1, minOf(w, h) / 60)
        var sum = 0.0
        var count = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                sum += luma(pixels[y * w + x])
                count++
                x += step
            }
            y += step
        }
        return if (count > 0) sum / count else 0.0
    }

    /**
     * Fraction of clipped low-saturation specular glare pixels inside the center nail ROI.
     */
    fun computeSpecularGlareRatio(bitmap: Bitmap): Double {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0.0
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val xStart = (w * 0.15).toInt()
        val xEnd = (w * 0.85).toInt().coerceAtLeast(xStart + 1)
        val yStart = (h * 0.15).toInt()
        val yEnd = (h * 0.85).toInt().coerceAtLeast(yStart + 1)
        val step = maxOf(1, minOf(w, h) / 60)
        var glare = 0
        var count = 0
        var y = yStart
        while (y < yEnd) {
            var x = xStart
            while (x < xEnd) {
                val px = pixels[y * w + x]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val sat = if (maxC > 0) (maxC - minC).toDouble() / maxC else 0.0
                if (maxC >= 246 && sat < 0.08) glare++
                count++
                x += step
            }
            y += step
        }
        return if (count > 0) glare.toDouble() / count else 0.0
    }

    private fun luma(pixel: Int): Double {
        return 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)
    }

    fun averageBitmaps(bitmaps: List<Bitmap>): Bitmap {
        if (bitmaps.size == 1) return bitmaps[0]
        val w = bitmaps[0].width
        val h = bitmaps[0].height
        val n = bitmaps.size
        val totalPixels = w * h
        val sumR = IntArray(totalPixels)
        val sumG = IntArray(totalPixels)
        val sumB = IntArray(totalPixels)

        for (bitmap in bitmaps) {
            val pixels = IntArray(totalPixels)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in 0 until totalPixels) {
                sumR[i] += Color.red(pixels[i])
                sumG[i] += Color.green(pixels[i])
                sumB[i] += Color.blue(pixels[i])
            }
            if (bitmap !== bitmaps[0]) bitmap.recycle()
        }

        val outPixels = IntArray(totalPixels)
        for (i in 0 until totalPixels) {
            outPixels[i] = Color.rgb(sumR[i] / n, sumG[i] / n, sumB[i] / n)
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            result.setPixels(outPixels, 0, w, 0, 0, w, h)
        } catch (_: Throwable) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    result.setPixel(x, y, outPixels[y * w + x])
                }
            }
        }
        return result
    }

    fun cropNailRegion(bitmap: Bitmap): Bitmap {
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height
        if (originalWidth <= 0 || originalHeight <= 0) return bitmap

        val cropWidth = (originalWidth * GUIDE_WIDTH_RATIO).toInt().coerceIn(1, originalWidth)
        val cropHeight = (cropWidth * GUIDE_HEIGHT_TO_WIDTH_RATIO).toInt().coerceIn(1, originalHeight)
        val cropX = ((originalWidth - cropWidth) / 2).coerceIn(0, originalWidth - cropWidth)
        val cropY = ((originalHeight - cropHeight) / 2).coerceIn(0, originalHeight - cropHeight)

        return Bitmap.createBitmap(bitmap, cropX, cropY, cropWidth, cropHeight)
    }

    fun rotateBitmapIfRequired(bitmap: Bitmap, path: String, forceMirrorHorizontal: Boolean = false): Bitmap {
        return try {
            val exifInterface = ExifInterface(path)
            val orientation = exifInterface.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = Matrix()
            var transformed = false

            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> {
                    matrix.postRotate(90f); transformed = true
                }
                ExifInterface.ORIENTATION_ROTATE_180 -> {
                    matrix.postRotate(180f); transformed = true
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> {
                    matrix.postRotate(270f); transformed = true
                }
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
                    matrix.postScale(-1f, 1f); transformed = true
                }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                    matrix.postScale(1f, -1f); transformed = true
                }
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f); matrix.postScale(-1f, 1f); transformed = true
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f); matrix.postScale(-1f, 1f); transformed = true
                }
            }
            if (forceMirrorHorizontal) {
                matrix.postScale(-1f, 1f)
                transformed = true
            }

            if (transformed) {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            } else {
                bitmap
            }
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun saveBitmapAsJpeg(bitmap: Bitmap, outFile: File, quality: Int = 95): Boolean {
        return try {
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun cleanupBurstFiles(files: List<File>, keepIndex: Int = 0) {
        for (i in files.indices) {
            if (i != keepIndex) {
                try {
                    if (files[i].exists()) {
                        files[i].delete()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    fun cleanupAllFiles(files: List<File>) {
        cleanupBurstFiles(files, keepIndex = -1)
    }

    // Small helper used in unit tests to verify aspect ratio drift without Android Rect APIs
    internal fun aspectRatio(w: Int, h: Int): Float = if (h > 0) w.toFloat() / h.toFloat() else 0f

    internal fun isAspectPreserved(srcW: Int, srcH: Int, dstW: Int, dstH: Int, tolerance: Float = 0.05f): Boolean {
        return abs(aspectRatio(srcW, srcH) - aspectRatio(dstW, dstH)) <= tolerance
    }
}
