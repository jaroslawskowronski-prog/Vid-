package pl.alpr.vision

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Offline first-pass OCR worker. It deliberately does not call Gemini or any network API. */
class OfflineAlprWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val WORK_NAME = "alpr_offline_video_analysis"
        const val KEY_URI = "video_uri"
        const val KEY_INTERVAL = "interval_seconds"
        private const val CHANNEL_ID = "alpr_analysis"
        private const val NOTIFICATION_ID = 4107
        private const val PREFS = "alpr_offline_analysis"
        // Candidate pattern only. A text match is never treated as a confirmed registration.
        private val POLISH_PLATE = Regex("(?i)^([A-Z]{1,3})[ -]?([A-Z0-9]{4,5})$")
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val rawUri = inputData.getString(KEY_URI) ?: return@withContext Result.failure()
        val uri = Uri.parse(rawUri)
        val intervalMs = (inputData.getInt(KEY_INTERVAL, 2).coerceIn(1, 10) * 1000L)
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val retriever = MediaMetadataRetriever()
        // If the optional model asset is unavailable, the app keeps the legacy OCR fallback.
        val plateDetector = try { YoloPlateDetector(applicationContext) } catch (_: Exception) { null }
        // COCO model detects car/motorcycle/bus/truck. It does not identify make or model.
        val vehicleDetector = try { YoloVehicleDetector(applicationContext) } catch (_: Exception) { null }
        try {
            setForeground(createForeground("Przygotowanie nagrania…", 0, 0))
            retriever.setDataSource(applicationContext, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: return@withContext Result.failure()
            val previousUri = prefs.getString("source_uri", null)
            if (previousUri != rawUri) {
                prefs.edit().putString("source_uri", rawUri).putLong("last_timestamp_ms", 0L)
                    .putInt("processed_frames", 0).putString("results", "[]").apply()
            }
            var timestamp = prefs.getLong("last_timestamp_ms", 0L).coerceAtLeast(0L)
            val results = JSONArray(prefs.getString("results", "[]") ?: "[]")
            var processed = prefs.getInt("processed_frames", 0)
            while (timestamp < durationMs && !isStopped) {
                val bitmap: Bitmap? = retriever.getFrameAtTime(timestamp * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                if (bitmap != null) {
                    var analysisBitmap: Bitmap = bitmap
                    try {
                        // Limit RAM and OCR cost on high-resolution CCTV recordings.
                        val longestSide = maxOf(bitmap.width, bitmap.height)
                        if (longestSide > 1280) {
                            val scale = 1280f / longestSide
                            val scaledWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
                            val scaledHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
                            analysisBitmap = Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
                        }
                        val vehicleRegions = try {
                            vehicleDetector?.detect(analysisBitmap).orEmpty()
                        } catch (_: Exception) { emptyList() }
                        val plateRegions = try {
                            plateDetector?.detect(analysisBitmap).orEmpty()
                        } catch (_: Exception) { emptyList() }
                        // Pair each detected plate with the vehicle whose box contains its centre.
                        // The plate and vehicle detectors are independent local ONNX models.
                        data class OcrTarget(
                            val bitmap: Bitmap,
                            val plateConfidence: Float,
                            val engine: String,
                            val vehicle: YoloVehicleDetector.Detection?
                        )
                        val ocrTargets = if (plateRegions.isNotEmpty()) {
                            plateRegions.mapNotNull { detection ->
                                val r = Rect(detection.bounds)
                                if (r.width() < 8 || r.height() < 4) null
                                else OcrTarget(
                                    Bitmap.createBitmap(analysisBitmap, r.left, r.top, r.width(), r.height()),
                                    detection.confidence,
                                    "YOLO11_PLATE_CROP",
                                    vehicleDetector?.associate(r, vehicleRegions)
                                )
                            }
                        } else listOf(OcrTarget(analysisBitmap, 0f,
                            if (plateDetector == null) "ML_KIT_FALLBACK" else "YOLO_NO_BOX_FALLBACK", null))

                        try {
                            for (target in ocrTargets) {
                                val ocrBitmap = target.bitmap
                                val detectorConfidence = target.plateConfidence
                                val engineName = target.engine
                                val vehicle = target.vehicle
                                try {
                                    val recognized = Tasks.await(recognizer.process(InputImage.fromBitmap(ocrBitmap, 0)))
                                    for (block in recognized.textBlocks) {
                                        for (line in block.lines) {
                                            val bounds = line.boundingBox ?: continue
                                            if (bounds.height() <= 0) continue
                                            val aspect = bounds.width().toFloat() / bounds.height().toFloat()
                                            if (aspect !in 1.4f..12.0f) continue
                                            val normalizedLine = line.text.uppercase(Locale.ROOT)
                                                .replace(Regex("[^A-Z0-9]"), "")
                                            val match = POLISH_PLATE.matchEntire(normalizedLine) ?: continue
                                            val prefix = match.groupValues[1]
                                            val suffix = match.groupValues[2]
                                            if (!suffix.any(Char::isDigit)) continue
                                            val normalized = prefix + suffix
                                            val existingIndex = (0 until results.length()).firstOrNull {
                                                results.optJSONObject(it)?.optString("plate") == normalized
                                            }
                                            if (existingIndex == null) {
                                                results.put(JSONObject().apply {
                                                    put("plate", normalized)
                                                    put("display", "$prefix $suffix")
                                                    put("firstSeenMs", timestamp)
                                                    put("lastSeenMs", timestamp)
                                                    put("timestampMs", timestamp)
                                                    put("sightings", 1)
                                                    put("ocrLine", line.text.take(160))
                                                    put("boxAspectRatio", aspect.toDouble())
                                                    put("detectorConfidence", detectorConfidence.toDouble())
                                                    put("status", "KANDYDAT_DO_WERYFIKACJI")
                                                    put("engine", engineName)
                                                    put("vehicleType", vehicle?.type ?: "NIEOKREŚLONY")
                                                    put("vehicleConfidence", vehicle?.confidence?.toDouble() ?: 0.0)
                                                    put("vehicleBounds", vehicle?.bounds?.let { box -> JSONArray().put(box.left).put(box.top).put(box.right).put(box.bottom) } ?: JSONArray())
                                                    put("vehicleDetectionEngine", if (vehicle != null) "YOLOv8n_COCO" else "BRAK_DOPASOWANIA")
                                                    // Make/model and colour need dedicated classifiers; never guess them.
                                                    put("make", "NIEUSTALONA")
                                                    put("model", "NIEUSTALONY")
                                                    put("color", "NIEUSTALONY")
                                                })
                                            } else {
                                                results.optJSONObject(existingIndex)?.let { item ->
                                                    item.put("lastSeenMs", timestamp)
                                                    item.put("sightings", item.optInt("sightings", 1) + 1)
                                                    item.put("timestampMs", timestamp)
                                                    item.put("detectorConfidence", maxOf(item.optDouble("detectorConfidence", 0.0), detectorConfidence.toDouble()))
                                                    if (engineName == "YOLO11_PLATE_CROP") item.put("engine", engineName)
                                                    if (vehicle != null && vehicle.confidence > item.optDouble("vehicleConfidence", 0.0)) {
                                                        item.put("vehicleType", vehicle.type)
                                                        item.put("vehicleConfidence", vehicle.confidence.toDouble())
                                                        item.put("vehicleBounds", JSONArray().put(vehicle.bounds.left).put(vehicle.bounds.top).put(vehicle.bounds.right).put(vehicle.bounds.bottom))
                                                        item.put("vehicleDetectionEngine", "YOLOv8n_COCO")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    if (ocrBitmap !== analysisBitmap) ocrBitmap.recycle()
                                }
                            }
                        } finally {
                            // All cropped bitmaps are released above, including after OCR errors.
                        }
                    } finally {
                        if (analysisBitmap !== bitmap) analysisBitmap.recycle()
                        bitmap.recycle()
                    }
                }
                processed++
                timestamp += intervalMs
                prefs.edit().putLong("last_timestamp_ms", timestamp)
                    .putLong("duration_ms", durationMs).putInt("processed_frames", processed)
                    .putString("results", results.toString()).putString("status", "RUNNING").apply()
                if (processed % 3 == 0) setForeground(createForeground("Analiza offline: ${((timestamp * 100) / durationMs).coerceAtMost(100)}%", timestamp, durationMs))
            }
            if (isStopped) {
                prefs.edit().putString("status", "STOPPED").apply()
                Result.success()
            } else {
                prefs.edit().putString("status", "COMPLETED").apply()
                setForeground(createForeground("Analiza zakończona", durationMs, durationMs))
                Result.success()
            }
        } catch (e: Exception) {
            if (isStopped) {
                prefs.edit().putString("status", "STOPPED").apply()
                Result.success()
            } else {
                prefs.edit().putString("status", "ERROR: ${e.message ?: e.javaClass.simpleName}").apply()
                // Do not create an endless retry loop for an unreadable or unsupported source file.
                Result.failure()
            }
        } finally {
            retriever.release()
            recognizer.close()
            plateDetector?.close()
            vehicleDetector?.close()
        }
    }

    override fun onStopped() {
        applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("status", "STOPPED").apply()
        super.onStopped()
    }

    private fun createForeground(message: String, current: Long, total: Long): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Analiza ALPR", NotificationManager.IMPORTANCE_LOW))
        }
        val percent = if (total > 0) ((current * 100 / total).toInt()).coerceIn(0, 100) else 0
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("ALPR Vision AI")
            .setContentText(message)
            .setProgress(100, percent, total <= 0)
            .setOngoing(percent < 100)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }
}
