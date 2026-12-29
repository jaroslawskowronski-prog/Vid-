package pl.alpr.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/** COCO YOLOv8n detector. It detects vehicle categories, not make/model. */
class YoloVehicleDetector(context: Context) : AutoCloseable {
    companion object {
        const val MODEL_ASSET = "models/yolov8n.onnx"
        private const val INPUT_W = 640
        private const val INPUT_H = 480
        private const val CONFIDENCE_THRESHOLD = 0.30f
        private const val IOU_THRESHOLD = 0.50f
        private val VEHICLE_CLASSES = mapOf(2 to "SAMOCHÓD", 3 to "MOTOCYKL", 5 to "AUTOBUS", 7 to "CIĘŻARÓWKA")
    }

    data class Detection(val bounds: Rect, val confidence: Float, val type: String)
    private data class Prepared(val bitmap: Bitmap, val scale: Float, val padX: Float, val padY: Float)

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    init {
        val bytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(2)
        }
        session = env.createSession(bytes, options)
        inputName = session.inputNames.first()
    }

    fun detect(source: Bitmap): List<Detection> {
        val prepared = letterbox(source)
        val pixels = IntArray(INPUT_W * INPUT_H)
        prepared.bitmap.getPixels(pixels, 0, INPUT_W, 0, 0, INPUT_W, INPUT_H)
        prepared.bitmap.recycle()
        val plane = INPUT_W * INPUT_H
        val input = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            input[i] = ((p shr 16) and 255) / 255f
            input[plane + i] = ((p shr 8) and 255) / 255f
            input[2 * plane + i] = (p and 255) / 255f
        }
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, INPUT_H.toLong(), INPUT_W.toLong()))
        try {
            val output = session.run(mapOf(inputName to tensor))
            try {
                val result = output[0] as? OnnxTensor ?: return emptyList()
                val shape = result.info.shape
                if (shape.size < 3) return emptyList()
                val a = shape[shape.size - 2].toInt()
                val b = shape[shape.size - 1].toInt()
                // YOLOv8 COCO output: [1, 84, anchors] or [1, anchors, 84].
                val channelFirst = a == 84 || (a in 80..100 && b > a)
                val channels = if (channelFirst) a else b
                val count = if (channelFirst) b else a
                if (channels < 8) return emptyList()
                val buffer = result.floatBuffer
                val data = FloatArray(buffer.remaining()).also { buffer.get(it) }
                fun at(i: Int, c: Int): Float = if (channelFirst) data[c * count + i] else data[i * channels + c]
                val candidates = ArrayList<Detection>()
                for (i in 0 until count) {
                    var bestClass = -1
                    var bestScore = 0f
                    for (classId in VEHICLE_CLASSES.keys) {
                        if (classId + 4 >= channels) continue
                        val score = at(i, classId + 4)
                        if (score > bestScore) { bestScore = score; bestClass = classId }
                    }
                    if (bestClass < 0 || !bestScore.isFinite() || bestScore < CONFIDENCE_THRESHOLD) continue
                    val cx = at(i, 0); val cy = at(i, 1); val w = at(i, 2); val h = at(i, 3)
                    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) continue
                    val left = ((cx - w / 2f - prepared.padX) / prepared.scale).toInt().coerceIn(0, source.width - 1)
                    val top = ((cy - h / 2f - prepared.padY) / prepared.scale).toInt().coerceIn(0, source.height - 1)
                    val right = ((cx + w / 2f - prepared.padX) / prepared.scale).toInt().coerceIn(left + 1, source.width)
                    val bottom = ((cy + h / 2f - prepared.padY) / prepared.scale).toInt().coerceIn(top + 1, source.height)
                    if (right - left >= 20 && bottom - top >= 12) candidates.add(Detection(Rect(left, top, right, bottom), bestScore, VEHICLE_CLASSES.getValue(bestClass)))
                }
                return nms(candidates)
            } finally { output.close() }
        } finally { tensor.close() }
    }

    /** Best vehicle containing the plate centre; otherwise the vehicle with greatest overlap. */
    fun associate(plate: Rect, vehicles: List<Detection>): Detection? {
        if (vehicles.isEmpty()) return null
        val cx = plate.centerX(); val cy = plate.centerY()
        val containing = vehicles.filter { it.bounds.contains(cx, cy) }
        if (containing.isNotEmpty()) return containing.maxByOrNull { it.confidence }
        return vehicles.map { it to iou(plate, it.bounds) }.filter { it.second > 0.01f }
            .maxByOrNull { it.second }?.first
    }

    private fun nms(items: List<Detection>): List<Detection> {
        val kept = ArrayList<Detection>()
        for (item in items.sortedByDescending { it.confidence }) {
            if (kept.none { it.type == item.type && iou(it.bounds, item.bounds) > IOU_THRESHOLD }) kept.add(item)
        }
        return kept.take(30)
    }

    private fun iou(a: Rect, b: Rect): Float {
        val l = max(a.left, b.left); val t = max(a.top, b.top)
        val r = min(a.right, b.right); val bot = min(a.bottom, b.bottom)
        val inter = max(0, r - l) * max(0, bot - t).toFloat()
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    private fun letterbox(source: Bitmap): Prepared {
        val scale = min(INPUT_W.toFloat() / source.width, INPUT_H.toFloat() / source.height)
        val w = max(1, (source.width * scale).toInt())
        val h = max(1, (source.height * scale).toInt())
        val resized = Bitmap.createScaledBitmap(source, w, h, true)
        val out = Bitmap.createBitmap(INPUT_W, INPUT_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(114, 114, 114))
        val px = (INPUT_W - w) / 2f; val py = (INPUT_H - h) / 2f
        canvas.drawBitmap(resized, px, py, null)
        if (resized !== source) resized.recycle()
        return Prepared(out, scale, px, py)
    }

    override fun close() { session.close() }
}
