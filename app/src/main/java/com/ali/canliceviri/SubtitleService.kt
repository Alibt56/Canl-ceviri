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
import android.graphics.drawable.GradientDrawable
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class SubtitleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleContainer: LinearLayout
    private lateinit var subtitleView: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var scanBox: FrameLayout
    private lateinit var scanParams: WindowManager.LayoutParams

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var translator: Translator? = null
    private var textRecognizer: TextRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())

    private var currentSrc = ""
    private var currentTgt = ""
    private var lastText = ""
    private var isProcessing = false
    private var isPaused = false
    private var isModelReady = false
    private var emptyCount = 0

    private val scanLoop = object : Runnable {
        override fun run() {
            applySavedStyle()
            refreshEnginesIfNeeded()
            if (!isPaused) {
                captureCleanFrame()
            }
            handler.postDelayed(this, 300)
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
            if (!::subtitleContainer.isInitialized) {
                setupFloatingWindows()
            }
            refreshEnginesIfNeeded()

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection?.stop()
            mediaProjection = manager.getMediaProjection(resultCode, data)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, handler)

            setupVirtualDisplayOnce()
            handler.removeCallbacks(scanLoop)
            handler.post(scanLoop)
        } catch (e: Exception) {
            Toast.makeText(this, "Hata: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "canli_ceviri_kanal"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Canlı Altyazı Çeviri", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Canlı Çeviri Aktif")
            .setContentText("Altyazılar anlık çevriliyor")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupVirtualDisplayOnce() {
        val metrics = resources.displayMetrics
        // Dikey ve yatay geçişlerde çökmemesi için ekranın mevcut boyutunu kullan, yeniden yaratma
        val w = metrics.widthPixels.coerceAtLeast(1)
        val h = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        virtualDisplay?.release()
        imageReader?.close()

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CanliCeviriEkran",
            w,
            h,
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
        val alphaPercent = prefs.getInt("bg_alpha", 85)
        val alphaByte = ((alphaPercent / 100.0) * 255).toInt().coerceIn(0, 255)

        subtitleView.textSize = size
        subtitleView.setTextColor(color)
        subtitleContainer.setBackgroundColor(Color.argb(alphaByte, 0, 0, 0))
    }

    private fun refreshEnginesIfNeeded() {
        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val src = prefs.getString("src", TranslateLanguage.ENGLISH) ?: TranslateLanguage.ENGLISH
        val tgt = prefs.getString("tgt", TranslateLanguage.TURKISH) ?: TranslateLanguage.TURKISH

        if (src != currentSrc || tgt != currentTgt || translator == null || textRecognizer == null) {
            currentSrc = src
            currentTgt = tgt
            isModelReady = false
            lastText = ""

            textRecognizer?.close()
            textRecognizer = when (src) {
                TranslateLanguage.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                TranslateLanguage.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                TranslateLanguage.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }

            translator?.close()
            val options = TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
            val newTranslator = Translation.getClient(options)
            translator = newTranslator

            if (::subtitleView.isInitialized) {
                subtitleView.text = "Dil paketi hazırlanıyor..."
                subtitleView.visibility = View.VISIBLE
            }

            newTranslator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    isModelReady = true
                    if (::subtitleView.isInitialized) {
                        subtitleView.text = "Hazır! Çerçeveyi altyazıya getirin"
                    }
                }
                .addOnFailureListener {
                    if (::subtitleView.isInitialized) {
                        subtitleView.text = "Dil paketi indirilemedi (İnternet gerekli)"
                    }
                }
        }
    }
        private fun setupFloatingWindows() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        scanBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(3, Color.argb(170, 255, 235, 59))
                cornerRadius = 10f
            }
        }

        val resizeHandle = TextView(this).apply {
            text = "◢"
            textSize = 16f
            setTextColor(Color.YELLOW)
            setPadding(18, 10, 12, 6)
        }
        scanBox.addView(
            resizeHandle,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )

        scanParams = WindowManager.LayoutParams(
            (screenW * 0.88).toInt(),
            (screenH * 0.15).toInt(),
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW * 0.06).toInt()
            y = (screenH * 0.62).toInt()
        }

        scanBox.setOnTouchListener(object : View.OnTouchListener {
            private var initX = 0
            private var initY = 0
            private var touchX = 0f
            private var touchY = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = scanParams.x
                        initY = scanParams.y
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        scanParams.x = (initX + (event.rawX - touchX).toInt()).coerceAtLeast(0)
                        scanParams.y = (initY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                        windowManager.updateViewLayout(scanBox, scanParams)
                        lastText = ""
                        return true
                    }
                }
                return false
            }
        })

        resizeHandle.setOnTouchListener(object : View.OnTouchListener {
            private var initW = 0
            private var initH = 0
            private var touchX = 0f
            private var touchY = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initW = scanParams.width
                        initH = scanParams.height
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val curW = resources.displayMetrics.widthPixels
                        val curH = resources.displayMetrics.heightPixels
                        scanParams.width = (initW + (event.rawX - touchX).toInt()).coerceIn(160, curW)
                        scanParams.height = (initH + (event.rawY - touchY).toInt()).coerceIn(60, (curH * 0.5).toInt())
                        windowManager.updateViewLayout(scanBox, scanParams)
                        lastText = ""
                        return true
                    }
                }
                return false
            }
        })

        windowManager.addView(scanBox, scanParams)

        subtitleContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 14, 16, 14)
        }

        subtitleView = TextView(this).apply {
            text = "Çerçeveyi videodaki altyazıya getirin"
            gravity = Gravity.CENTER
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        pauseBtn = TextView(this).apply {
            text = "⏸"
            textSize = 20f
            setTextColor(Color.YELLOW)
            setPadding(20, 8, 12, 8)
            setOnClickListener {
                isPaused = !isPaused
                if (isPaused) {
                    text = "▶"
                    scanBox.visibility = View.INVISIBLE
                    subtitleView.text = "Duraklatıldı (Devam için ▶ basın)"
                    subtitleView.visibility = View.VISIBLE
                } else {
                    text = "⏸"
                    scanBox.visibility = View.VISIBLE
                    lastText = ""
                }
            }
        }

        subtitleContainer.addView(subtitleView)
        subtitleContainer.addView(pauseBtn)
        applySavedStyle()

        val subParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 120
        }

        subtitleView.setOnTouchListener(object : View.OnTouchListener {
            private var initialY = 0
            private var initialTouchY = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialY = subParams.y
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        subParams.y = initialY - (event.rawY - initialTouchY).toInt()
                        windowManager.updateViewLayout(subtitleContainer, subParams)
                        return true
                    }
                }
                return false
            }
        })

        windowManager.addView(subtitleContainer, subParams)
    }

    private fun filterBySelectedScript(raw: String): String {
        return when (currentSrc) {
            TranslateLanguage.KOREAN -> raw.filter { ch ->
                ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF' || ch in '\u3130'..'\u318F' || ch in " ?!.,"
            }.replace(Regex("\\s+"), " ").trim()

            TranslateLanguage.JAPANESE -> raw.filter { ch ->
                ch in '\u3040'..'\u30FF' || ch in '\u4E00'..'\u9FFF' || ch in " 。、？！"
            }.replace(Regex("\\s+"), " ").trim()

            TranslateLanguage.CHINESE -> raw.filter { ch ->
                ch in '\u4E00'..'\u9FFF' || ch in " 。，？！"
            }.replace(Regex("\\s+"), " ").trim()

            else -> raw.filter { ch ->
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in " .,?!'\"-:;äöüßéèêàâçñ"
            }.replace(Regex("\\s+"), " ").trim()
        }
    }

    private fun captureCleanFrame() {
        if (isProcessing || !isModelReady) return
        isProcessing = true

        // Sarı çerçevenin çizgileri OCR'ı bozmasın diye okuma anında gizle
        scanBox.visibility = View.INVISIBLE

        handler.postDelayed({
            processLatestFrame()
        }, 25)
    }

    private fun processLatestFrame() {
        val reader = imageReader
        val recognizer = textRecognizer
        if (reader == null || recognizer == null) {
            if (!isPaused) scanBox.visibility = View.VISIBLE
            isProcessing = false
            return
        }

        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        }

        if (image == null) {
            if (!isPaused) scanBox.visibility = View.VISIBLE
            isProcessing = false
            return
        }

        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val rawBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            val imgW = image.width
            val imgH = image.height
            image.close()

            if (!isPaused) scanBox.visibility = View.VISIBLE

            // Ekran döndüyse (yatay/dikey) koordinatları görüntü boyutuna oranla
            val screenW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
            val screenH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
            val scaleX = imgW.toFloat() / screenW
            val scaleY = imgH.toFloat() / screenH

            val loc = IntArray(2)
            scanBox.getLocationOnScreen(loc)

            // Çerçeve kenarına yakın yazıları kesmemek için %12 tampon pay ekle
            val padX = (scanBox.width * 0.06f).toInt()
            val padY = (scanBox.height * 0.12f).toInt()

            val cropX = ((loc[0] - padX) * scaleX).toInt().coerceIn(0, (imgW - 20).coerceAtLeast(0))
            val cropY = ((loc[1] - padY) * scaleY).toInt().coerceIn(0, (imgH - 20).coerceAtLeast(0))
            val cropW = ((scanBox.width + padX * 2) * scaleX).toInt().coerceIn(20, (imgW - cropX).coerceAtLeast(20))
            val cropH = ((scanBox.height + padY * 2) * scaleY).toInt().coerceIn(20, (imgH - cropY).coerceAtLeast(20))

            val cropped = Bitmap.createBitmap(rawBitmap, cropX, cropY, cropW, cropH)
            rawBitmap.recycle()

            val inputImage = InputImage.fromBitmap(cropped, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val rawJoined = visionText.text.replace("\n", " ").trim()
                    val filtered = filterBySelectedScript(rawJoined)

                    val minLen = if (currentSrc in listOf(
                            TranslateLanguage.JAPANESE,
                            TranslateLanguage.KOREAN,
                            TranslateLanguage.CHINESE
                        )
                    ) 2 else 3

                    if (filtered.length >= minLen) {
                        emptyCount = 0
                        translateAndShow(filtered)
                    } else {
                        emptyCount++
                        if (emptyCount >= 3) {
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
            if (!isPaused) scanBox.visibility = View.VISIBLE
            isProcessing = false
        }
    }

    private fun translateAndShow(sourceText: String) {
        if (sourceText == lastText) return
        lastText = sourceText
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
        if (::subtitleContainer.isInitialized) {
            try { windowManager.removeView(subtitleContainer) } catch (_: Exception) {}
        }
        if (::scanBox.isInitialized) {
            try { windowManager.removeView(scanBox) } catch (_: Exception) {}
        }
        translator?.close()
        textRecognizer?.close()
    }
}
