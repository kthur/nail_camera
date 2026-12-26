package com.example.nailnutri.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1-stage lightweight Nail ROI binary mask segmenter (nail_roi_v1.tflite).
 * Crops the nail region with margin before TTA classification, reducing the framing gap
 * observed on uncropped full photos. Falls back safely to the original bitmap whenever
 * the asset is absent, inference fails, or detected nail area is outside [3%, 95%].
 */
object NailRoiDetector {

    const val DEFAULT_MODEL_PATH = "nail_roi_v1.tflite"
    const val MASK_THRESHOLD = 0.50f
    const val BBOX_MARGIN_RATIO = 0.12f
    const val MIN_AREA_RATIO = 0.03f
    const val MAX_AREA_RATIO = 0.95f

    data class NormalizedBox(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    data class RoiResult(
        val bitmap: Bitmap,
        val box: NormalizedBox?,
        val areaRatio: Float,
        val usedFallback: Boolean
    )

    internal data class LetterboxMeta(
        val origW: Int,
        val origH: Int,
        val newW: Int,
        val newH: Int,
        val offX: Int,
        val offY: Int,
        val scale: Float
    )

    private var interpreter: Interpreter? = null
    private var loadAttempted = false
    private var inputSize = 192

    @Synchronized
    fun load(context: Context, modelPath: String = DEFAULT_MODEL_PATH): Boolean {
        if (interpreter != null) return true
        if (loadAttempted) return false
        loadAttempted = true
        return try {
            val buffer = loadModelFile(context, modelPath)
            val opts = Interpreter.Options().apply { setNumThreads(2) }
            val interp = Interpreter(buffer, opts)
            val inShape = interp.getInputTensor(0).shape()
            val outShape = interp.getOutputTensor(0).shape()
            val inType = interp.getInputTensor(0).dataType()
            if (inShape.size != 4 || inShape[1] != inShape[2] || inShape[3] != 3 ||
                outShape.size < 3 || inType != DataType.FLOAT32
            ) {
                interp.close()
                false
            } else {
                inputSize = inShape[1]
                interpreter = interp
                true
            }
        } catch (_: Throwable) {
            interpreter = null
            false
        }
    }

    @Synchronized
    fun release() {
        try {
            interpreter?.close()
        } catch (_: Throwable) {
        }
        interpreter = null
        loadAttempted = false
    }

    private fun loadModelFile(context: Context, modelPath: String): MappedByteBuffer {
        context.assets.openFd(modelPath).use { afd ->
            afd.createInputStream().use { stream ->
                return stream.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
        }
    }

    fun detectAndCrop(context: Context, bitmap: Bitmap): RoiResult {
        if (bitmap.width < 16 || bitmap.height < 16 || !load(context)) {
            return RoiResult(bitmap, null, 0f, usedFallback = true)
        }
        val interp = synchronized(this) { interpreter } ?: return RoiResult(bitmap, null, 0f, usedFallback = true)
        return try {
            val (lbBitmap, meta) = letterboxBitmap(bitmap, inputSize)
            val inputBuf = ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3).order(ByteOrder.nativeOrder())
            val pixels = IntArray(inputSize * inputSize)
            lbBitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
            if (lbBitmap !== bitmap) lbBitmap.recycle()

            for (p in pixels) {
                val r = ((p shr 16) and 0xFF) / 127.5f - 1.0f
                val g = ((p shr 8) and 0xFF) / 127.5f - 1.0f
                val b = (p and 0xFF) / 127.5f - 1.0f
                inputBuf.putFloat(r)
                inputBuf.putFloat(g)
                inputBuf.putFloat(b)
            }
            inputBuf.rewind()

            val outArray = Array(1) { Array(inputSize) { Array(inputSize) { FloatArray(1) } } }
            synchronized(this) {
                interp.run(inputBuf, outArray)
            }

            val flat = FloatArray(inputSize * inputSize)
            var idx = 0
            for (y in 0 until inputSize) {
                for (x in 0 until inputSize) {
                    flat[idx++] = outArray[0][y][x][0]
                }
            }

            val (box, areaRatio) = extractLargestComponentBox(
                probs = flat,
                width = inputSize,
                height = inputSize,
                meta = meta,
                threshold = MASK_THRESHOLD,
                marginRatio = BBOX_MARGIN_RATIO,
                minAreaRatio = MIN_AREA_RATIO,
                maxAreaRatio = MAX_AREA_RATIO
            ) ?: return RoiResult(bitmap, null, 0f, usedFallback = true)

            val cx0 = (box.x0 * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
            val cy0 = (box.y0 * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
            val cx1 = (box.x1 * bitmap.width).toInt().coerceIn(cx0 + 1, bitmap.width)
            val cy1 = (box.y1 * bitmap.height).toInt().coerceIn(cy0 + 1, bitmap.height)
            val cw = cx1 - cx0
            val ch = cy1 - cy0
            if (cw < 8 || ch < 8) {
                return RoiResult(bitmap, null, areaRatio, usedFallback = true)
            }
            val cropped = Bitmap.createBitmap(bitmap, cx0, cy0, cw, ch)
            RoiResult(cropped, box, areaRatio, usedFallback = false)
        } catch (_: Throwable) {
            RoiResult(bitmap, null, 0f, usedFallback = true)
        }
    }

    internal fun letterboxBitmap(src: Bitmap, size: Int): Pair<Bitmap, LetterboxMeta> {
        val w = src.width
        val h = src.height
        val scale = size.toFloat() / max(1, max(w, h)).toFloat()
        val newW = (w * scale).roundToInt().coerceIn(1, size)
        val newH = (h * scale).roundToInt().coerceIn(1, size)
        val offX = (size - newW) / 2
        val offY = (size - newH) / 2

        val canvasBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawColor(Color.rgb(128, 128, 128))
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, Rect(0, 0, w, h), Rect(offX, offY, offX + newW, offY + newH), paint)
        return canvasBmp to LetterboxMeta(w, h, newW, newH, offX, offY, scale)
    }

    /**
     * Pure JVM-testable largest connected component extraction in normalized original image coordinates.
     * Returns null when mask is empty or area ratio relative to unpadded image is outside [minAreaRatio, maxAreaRatio].
     */
    internal fun extractLargestComponentBox(
        probs: FloatArray,
        width: Int,
        height: Int,
        meta: LetterboxMeta,
        threshold: Float = MASK_THRESHOLD,
        marginRatio: Float = BBOX_MARGIN_RATIO,
        minAreaRatio: Float = MIN_AREA_RATIO,
        maxAreaRatio: Float = MAX_AREA_RATIO
    ): Pair<NormalizedBox, Float>? {
        val visited = BooleanArray(width * height)
        val queue = ArrayDeque<Int>()
        var bestCount = 0
        var bestMinX = 0
        var bestMinY = 0
        var bestMaxX = 0
        var bestMaxY = 0
        var bestValidArea = 0

        val vx0 = meta.offX.coerceIn(0, width)
        val vy0 = meta.offY.coerceIn(0, height)
        val vx1 = (meta.offX + meta.newW).coerceIn(vx0, width)
        val vy1 = (meta.offY + meta.newH).coerceIn(vy0, height)

        for (y in vy0 until vy1) {
            for (x in vx0 until vx1) {
                val start = y * width + x
                if (visited[start] || probs[start] < threshold) continue

                visited[start] = true
                queue.clear()
                queue.add(start)
                var count = 0
                var validCount = 0
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y

                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    val cx = cur % width
                    val cy = cur / width
                    count++
                    if (cx in vx0 until vx1 && cy in vy0 until vy1) validCount++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    val neighbors = intArrayOf(cur - 1, cur + 1, cur - width, cur + width)
                    for (n in neighbors) {
                        if (n < 0 || n >= probs.size) continue
                        val nx = n % width
                        val ny = n / width
                        if (kotlin.math.abs(nx - cx) + kotlin.math.abs(ny - cy) != 1) continue
                        if (!visited[n] && probs[n] >= threshold) {
                            visited[n] = true
                            queue.add(n)
                        }
                    }
                }

                if (count > bestCount) {
                    bestCount = count
                    bestValidArea = validCount
                    bestMinX = minX
                    bestMaxX = maxX
                    bestMinY = minY
                    bestMaxY = maxY
                }
            }
        }

        val validPixels = max(1, (vx1 - vx0) * (vy1 - vy0))
        val areaRatio = bestValidArea.toFloat() / validPixels.toFloat()
        if (bestCount == 0 || areaRatio < minAreaRatio || areaRatio > maxAreaRatio) {
            return null
        }

        val invScale = 1.0f / max(1e-6f, meta.scale)
        val x0 = ((bestMinX - meta.offX) * invScale).coerceIn(0f, meta.origW.toFloat())
        val y0 = ((bestMinY - meta.offY) * invScale).coerceIn(0f, meta.origH.toFloat())
        val x1 = (((bestMaxX + 1) - meta.offX) * invScale).coerceIn(0f, meta.origW.toFloat())
        val y1 = (((bestMaxY + 1) - meta.offY) * invScale).coerceIn(0f, meta.origH.toFloat())
        val bw = x1 - x0
        val bh = y1 - y0
        if (bw < 8f || bh < 8f) return null

        val padX = bw * marginRatio
        val padY = bh * marginRatio
        val box = NormalizedBox(
            x0 = (max(0f, x0 - padX) / meta.origW).coerceIn(0f, 1f),
            y0 = (max(0f, y0 - padY) / meta.origH).coerceIn(0f, 1f),
            x1 = (min(meta.origW.toFloat(), x1 + padX) / meta.origW).coerceIn(0f, 1f),
            y1 = (min(meta.origH.toFloat(), y1 + padY) / meta.origH).coerceIn(0f, 1f)
        )
        return box to areaRatio
    }
}
