package com.ali.canliceviri

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class SubtitleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleView: TextView
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var translator: Translator? = null
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val handler = Handler(Looper.getMainLooper())

    private var currentSrc = ""
    private var currentTgt = ""
    private var lastText = ""
    private var isProcessing = false
    private var emptyCount = 0
    private var overlayTopRatio = 0.72f
    private var overlayBottomRatio = 0.88f

    private val scanLoop = object : Runnable {
        override fun run() {
            applySavedStyle()
            processLatestFrame()
            handler.postDelayed(this, 850)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForegroundNotification()
            if (!::subtitleView.isInitialized) {
                setupFloatingWindow()
            }
            refreshTranslator()

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection?.stop()
            mediaProjection = manager.getMediaProjection(resultCode, data)

            // Android 14+ için zorunlu callback kaydı
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, handler)

            setupVirtualDisplay()
            handler.removeCallbacks(scanLoop)
            handler.post(scanLoop)
        } catch (e: Exception) {
            Toast.makeText(this, "Başlatma hatası: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "canli_ceviri_kanal"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Canlı Altyazı Çeviri", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Canlı Çeviri Aktif")
            .setContentText("Videodaki altyazılar anlık çevriliyor")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupVirtualDisplay() {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        virtualDisplay?.release()
        imageReader?.close()

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CanliCeviriEkran",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun applySavedStyle() {
        if (!::subtitleView.isInitialized) return
        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val size = prefs.getInt("text_size", 18).toFloat()
        val color = prefs.getInt("text_color", Color.WHITE)
        val alphaPercent = prefs.getInt("bg_alpha", 80)
        val alphaByte = ((alphaPercent / 100.0) * 255).toInt().coerceIn(0, 255)

        subtitleView.textSize = size
        subtitleView.setTextColor(color)
        subtitleView.setBackgroundColor(Color.argb(alphaByte, 0, 0, 0))
    }

    private fun refreshTranslator() {
        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val src = prefs.getString("src", TranslateLanguage.ENGLISH) ?: TranslateLanguage.ENGLISH
        val tgt = prefs.getString("tgt", TranslateLanguage.TURKISH) ?: TranslateLanguage.TURKISH

        if (src != currentSrc || tgt != currentTgt || translator == null) {
            translator?.close()
            currentSrc = src
            currentTgt = tgt
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(tgt)
                .build()
            translator = Translation.getClient(options)
        }
    }

    private fun setupFloatingWindow() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        subtitleView = TextView(this).apply {
            text = "Altyazı bekleniyor... (Sürükleyerek taşıyın)"
            gravity = Gravity.CENTER
            setPadding(32, 18, 32, 18)
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
        }
        applySavedStyle()

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 140
        }

        subtitleView.setOnTouchListener(object : View.OnTouchListener {
            private var initialY = 0
            private var initialTouchY = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialY = params.y
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.y = initialY - (event.rawY - initialTouchY).toInt()
                        windowManager.updateViewLayout(subtitleView, params)
                        updateOverlayRatios()
                        return true
                    }
                }
                return false
            }
        })

        windowManager.addView(subtitleView, params)
    }

    private fun updateOverlayRatios() {
        val loc = IntArray(2)
        subtitleView.getLocationOnScreen(loc)
        val screenH = resources.displayMetrics.heightPixels.toFloat()
        if (screenH > 0) {
            overlayTopRatio = (loc[1] / screenH).coerceIn(0f, 1f)
            overlayBottomRatio = ((loc[1] + subtitleView.height) / screenH).coerceIn(0f, 1f)
        }
    }

    private fun processLatestFrame() {
        if (isProcessing) return
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return

        isProcessing = true
        updateOverlayRatios()

        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val fullBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)
            image.close()

            val h = fullBitmap.height
            val w = image.width
            val cropTop = (h * 0.55).toInt()
            val cropHeight = (h * 0.38).toInt()
            val cropped = Bitmap.createBitmap(fullBitmap, 0, cropTop, w, cropHeight)
            fullBitmap.recycle()

            val inputImage = InputImage.fromBitmap(cropped, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val validLines = mutableListOf<String>()
                    for (block in visionText.textBlocks) {
                        val box = block.boundingBox ?: continue
                        val blockCenterY = (cropTop + box.centerY()).toFloat() / h.toFloat()
                        val hitsOwnOverlay = subtitleView.visibility == View.VISIBLE &&
                                blockCenterY in (overlayTopRatio - 0.03f)..(overlayBottomRatio + 0.03f)
                        if (!hitsOwnOverlay) {
                            validLines.add(block.text)
                        }
                    }

                    val detected = validLines.joinToString(" ")
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()

                    val lower = detected.lowercase()
                    val isNoise = lower.contains("altyazı bekleniyor") ||
                            lower.contains("reklamı atla") ||
                            lower.contains("skip ad")

                    if (detected.length >= 4 && detected.contains(" ") && !isNoise) {
                        emptyCount = 0
                        translateAndShow(detected)
                    } else {
                        emptyCount++
                        if (emptyCount >= 2) {
                            subtitleView.visibility = View.INVISIBLE
                            lastText = ""
                        }
                    }
                }
                .addOnCompleteListener {
                    cropped.recycle()
                    isProcessing = false
                }
        } catch (e: Exception) {
            try { image.close() } catch (_: Exception) {}
            isProcessing = false
        }
    }

    private fun translateAndShow(sourceText: String) {
        if (sourceText == lastText) return
        lastText = sourceText
        refreshTranslator()
        translator?.translate(sourceText)
            ?.addOnSuccessListener { translated ->
                subtitleView.text = translated
                subtitleView.visibility = View.VISIBLE
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(scanLoop)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (::subtitleView.isInitialized) {
            try { windowManager.removeView(subtitleView) } catch (_: Exception) {}
        }
        translator?.close()
        textRecognizer.close()
    }
}
