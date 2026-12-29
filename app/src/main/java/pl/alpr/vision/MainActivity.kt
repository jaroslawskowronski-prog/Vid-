package pl.alpr.vision

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.content.ContentValues
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import android.provider.MediaStore
import android.webkit.ValueCallback
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import androidx.webkit.WebViewAssetLoader
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var selectedVideoUri: Uri? = null
    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = filePathCallback
        filePathCallback = null
        val uris = if (result.resultCode == RESULT_OK) WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data) else null
        selectedVideoUri = uris?.firstOrNull()
        selectedVideoUri?.let { uri ->
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
        }
        callback?.onReceiveValue(uris)
    }
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    private var playerPanel: LinearLayout? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = callback
                    return try {
                        val openVideo = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "video/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    fileChooserLauncher.launch(openVideo)
                        true
                    } catch (e: Exception) {
                        filePathCallback = null
                        false
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?) =
                    request?.url?.let { assetLoader.shouldInterceptRequest(it) }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            loadUrl("https://appassets.androidplatform.net/assets/index.html")
        }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    private fun prefs() = EncryptedSharedPreferences.create(
        this, "alpr_secure_settings",
        MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private inner class AndroidBridge {
        @JavascriptInterface fun getGeminiApiKey(): String = prefs().getString("gemini_key", "") ?: ""
        @JavascriptInterface fun saveGeminiApiKey(key: String) {
            prefs().edit().putString("gemini_key", key).apply()
            runOnUiThread { Toast.makeText(this@MainActivity, "Zapisano klucz Gemini", Toast.LENGTH_SHORT).show() }
        }
        @JavascriptInterface fun startRtsp(url: String) {
            runOnUiThread { startRtspPlayer(url) }
        }
        @JavascriptInterface fun stopRtsp() {
            runOnUiThread { stopRtspPlayer() }
        }
        @JavascriptInterface fun startOfflineAnalysis(intervalSeconds: Int): String {
            val uri = selectedVideoUri ?: return "NO_VIDEO_SELECTED"
            val input = Data.Builder().putString(OfflineAlprWorker.KEY_URI, uri.toString())
                .putInt(OfflineAlprWorker.KEY_INTERVAL, intervalSeconds.coerceIn(1, 10)).build()
            val request = OneTimeWorkRequestBuilder<OfflineAlprWorker>().setInputData(input)
                .addTag(OfflineAlprWorker.WORK_NAME).build()
            WorkManager.getInstance(this@MainActivity).enqueueUniqueWork(OfflineAlprWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request)
            return "STARTED"
        }
        @JavascriptInterface fun stopOfflineAnalysis() {
            WorkManager.getInstance(this@MainActivity).cancelUniqueWork(OfflineAlprWorker.WORK_NAME)
        }
        @JavascriptInterface fun getOfflineAnalysisStatus(): String {
            val p = getSharedPreferences("alpr_offline_analysis", MODE_PRIVATE)
            return JSONObject().apply {
                put("status", p.getString("status", "IDLE"))
                put("lastTimestampMs", p.getLong("last_timestamp_ms", 0L))
                put("durationMs", p.getLong("duration_ms", 0L))
                put("processedFrames", p.getInt("processed_frames", 0))
                put("results", p.getString("results", "[]"))
            }.toString()
        }
        @JavascriptInterface fun saveCsv(csv: String, filename: String) {
            try {
                val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Nie można utworzyć pliku w Pobranych")
                    contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                } else {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                    java.io.File(dir, safeName).writeText(csv, Charsets.UTF_8)
                }
                runOnUiThread { Toast.makeText(this@MainActivity, "Zapisano raport CSV w folderze Pobrane", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Błąd zapisu CSV: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
        @JavascriptInterface fun captureRtspFrame(): String {
            if (playerPanel == null) return ""
            val surface = playerView.videoSurfaceView
            val texture = surface as? android.view.TextureView ?: return ""
            if (!texture.isAvailable) return ""
            val bitmap: Bitmap = texture.bitmap ?: return ""
            val scaled = if (bitmap.width > 1280) Bitmap.createScaledBitmap(bitmap, 1280, (bitmap.height * 1280f / bitmap.width).toInt(), true) else bitmap
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }

    private fun startRtspPlayer(url: String) {
        stopRtspPlayer()
        playerView = LayoutInflater.from(this).inflate(R.layout.player_view, root, false) as PlayerView
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        val close = Button(this).apply {
            text = "Zamknij podgląd"
            setOnClickListener { stopRtspPlayer() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0A0F1C.toInt())
            addView(playerView, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(close, LinearLayout.LayoutParams(-1, 48))
        }
        playerPanel = panel
        val lp = FrameLayout.LayoutParams(-1, dp(290), Gravity.BOTTOM)
        root.addView(panel, lp)

        val exo = ExoPlayer.Builder(this).build()
        player = exo
        playerView.player = exo
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) notifyJs("Połączono")
            }
            override fun onPlayerError(error: PlaybackException) {
                notifyJs("Błąd RTSP: ${error.errorCodeName}")
                Toast.makeText(this@MainActivity, "Błąd RTSP: ${error.message}", Toast.LENGTH_LONG).show()
            }
        })
        try {
            val source = RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(MediaItem.fromUri(url))
            exo.setMediaSource(source)
            exo.prepare()
            exo.playWhenReady = true
            notifyJs("Łączenie…")
        } catch (e: Exception) {
            notifyJs("Błąd adresu RTSP")
            Toast.makeText(this, "Nieprawidłowy adres RTSP: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRtspPlayer() {
        player?.release()
        player = null
        playerPanel?.let { root.removeView(it) }
        playerPanel = null
        notifyJs("Rozłączono")
    }

    private fun notifyJs(message: String) {
        if (::webView.isInitialized) webView.post {
            val safe = org.json.JSONObject.quote(message)
            webView.evaluateJavascript("window.onNativeRtspStatus && window.onNativeRtspStatus($safe);", null)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        stopRtspPlayer()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
