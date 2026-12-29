package pl.alpr.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Local YOLOv11 single-class license-plate detector (ONNX Runtime).
 * Model is downloaded by the GitHub Actions workflow into app/src/main/assets/models.
 * This class detects plate rectangles only; OCR is performed separately by ML Kit.
 */
class YoloPlateDetector(context: Context) : AutoCloseable {
    companion object {
        const val MODEL_ASSET = "models/license-plate-finetune-v1n.onnx"
        private const val INPUT_SIZE = 640
        private const val CONFIDENCE_THRESHOLD = 0.30f
        private const val IOU_THRESHOLD = 0.45f
        private const val MAX_DETECTIONS = 40
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    init {
        val modelBytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(2)
        }
        session = env.createSession(modelBytes, options)
        inputName = session.inputNames.first()
    }

    data class Detection(val bounds: Rect, val confidence: Float)
    private data class Letterbox(val bitmap: Bitmap, val scale: Float, val padX: Float, val padY: Float)

    fun detect(source: Bitmap): List<Detection> {
        val prepared = letterbox(source)
        val input = FloatArray(1 * 3 * INPUT_SIZE * INPUT_SIZE)
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        prepared.bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        val plane = INPUT_SIZE * INPUT_SIZE
        for (i in pixels.indices) {
            val p = pixels[i]
            input[i] = ((p shr 16) and 0xff) / 255f
            input[plane + i] = ((p shr 8) and 0xff) / 255f
            input[2 * plane + i] = (p and 0xff) / 255f
        }
        prepared.bitmap.recycle()

        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()))
        try {
            val result = session.run(mapOf(inputName to tensor))
            try {
                val tensorResult = result[0] as? OnnxTensor ?: return emptyList()
                val shape = tensorResult.info.shape
                val raw = tensorResult.floatBuffer
                val data = FloatArray(raw.remaining()).also { raw.get(it) }
                return decode(data, shape, source.width, source.height, prepared)
            } finally {
                result.close()
            }
        } finally {
            tensor.close()
        }
    }

    private fun decode(data: FloatArray, shape: LongArray, sourceW: Int, sourceH: Int, lb: Letterbox): List<Detection> {
        if (shape.size < 3) return emptyList()
        val dimA = shape[shape.size - 2].toInt()
        val dimB = shape[shape.size - 1].toInt()
        // YOLO detection exports are commonly [1, 5, N] or [1, N, 5].
        val channelsFirst = dimA in 5..128 && dimB > dimA
        val channels = if (channelsFirst) dimA else dimB
        val count = if (channelsFirst) dimB else dimA
        if (channels < 5 || data.size < channels * count) return emptyList()
        fun at(candidate: Int, channel: Int): Float =
            if (channelsFirst) data[channel * count + candidate] else data[candidate * channels + channel]

        val candidates = ArrayList<Detection>()
        for (i in 0 until count) {
            val confidence = at(i, 4)
            if (!confidence.isFinite() || confidence < CONFIDENCE_THRESHOLD) continue
            val cx = at(i, 0); val cy = at(i, 1); val w = at(i, 2); val h = at(i, 3)
            if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) continue
            val left = ((cx - w / 2f - lb.padX) / lb.scale).toInt().coerceIn(0, sourceW - 1)
            val top = ((cy - h / 2f - lb.padY) / lb.scale).toInt().coerceIn(0, sourceH - 1)
            val right = ((cx + w / 2f - lb.padX) / lb.scale).toInt().coerceIn(left + 1, sourceW)
            val bottom = ((cy + h / 2f - lb.padY) / lb.scale).toInt().coerceIn(top + 1, sourceH)
            if (right - left < 8 || bottom - top < 4) continue
            candidates.add(Detection(Rect(left, top, right, bottom), confidence))
        }
        return nonMaximumSuppression(candidates).take(MAX_DETECTIONS)
    }

    private fun nonMaximumSuppression(input: List<Detection>): List<Detection> {
        val sorted = input.sortedByDescending { it.confidence }
        val kept = ArrayList<Detection>()
        for (candidate in sorted) {
            if (kept.none { iou(it.bounds, candidate.bounds) > IOU_THRESHOLD }) kept.add(candidate)
        }
        return kept
    }

    private fun iou(a: Rect, b: Rect): Float {
        val intersection = Rect(a).apply { if (!intersect(b)) setEmpty() }
        val areaI = intersection.width().toFloat() * intersection.height().toFloat()
        val areaA = a.width().toFloat() * a.height()
        val areaB = b.width().toFloat() * b.height()
        val union = areaA + areaB - areaI
        return if (union > 0f) areaI / union else 0f
    }

    private fun letterbox(source: Bitmap): Letterbox {
        val scale = min(INPUT_SIZE.toFloat() / source.width, INPUT_SIZE.toFloat() / source.height)
        val resizedW = max(1, (source.width * scale).toInt())
        val resizedH = max(1, (source.height * scale).toInt())
        val resized = Bitmap.createScaledBitmap(source, resizedW, resizedH, true)
        val canvasBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(canvasBitmap)
        canvas.drawColor(android.graphics.Color.rgb(114, 114, 114))
        val padX = (INPUT_SIZE - resizedW) / 2f
        val padY = (INPUT_SIZE - resizedH) / 2f
        canvas.drawBitmap(resized, padX, padY, null)
        if (resized !== source) resized.recycle()
        return Letterbox(canvasBitmap, scale, padX, padY)
    }

    override fun close() { session.close() }
}
