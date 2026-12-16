package com.ali.canliceviri

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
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
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.arabic.ArabicTextRecognizerOptions
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File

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
    private var currentDisplayW = 0
    private var currentDisplayH = 0

    private val latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val koreanRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private val japaneseRecognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val chineseRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private val arabicRecognizer = TextRecognition.getClient(ArabicTextRecognizerOptions.Builder().build())

    private val languageIdentifier = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.55f).build()
    )

    private val translators = mutableMapOf<String, Translator>()
    private val downloadingModels = mutableSetOf<String>()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var isServiceAlive = false
    private var lastText = ""
    private var isProcessing = false
    private var isPaused = true
    private var emptyCount = 0

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!isServiceAlive) return
            val w = resources.displayMetrics.widthPixels
            val h = resources.displayMetrics.heightPixels
            if (w != currentDisplayW || h != currentDisplayH) {
                recreateDisplayAndRepositionBox(w, h)
            }
            applySavedStyle()
            if (!isPaused) {
                processLatestFrame()
            }
            val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
            val isPro = prefs.getBoolean("is_pro", false)
            val minSpeed = if (isPro) 200L else 500L
            val delayMs = prefs.getInt("scan_speed_ms", 500).toLong().coerceIn(minSpeed, 2000L)
            handler.postDelayed(this, delayMs)
        }
    }
        override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isServiceAlive) return
        handler.postDelayed({
            if (isServiceAlive) {
                val w = resources.displayMetrics.widthPixels
                val h = resources.displayMetrics.heightPixels
                recreateDisplayAndRepositionBox(w, h)
            }
        }, 200)
    }

    private fun recreateDisplayAndRepositionBox(newW: Int, newH: Int) {
        if (newW <= 0 || newH <= 0) return
        updateVirtualDisplaySize(newW, newH)
        if (::scanBox.isInitialized && ::scanParams.isInitialized) {
            val isLandscape = newW > newH
            scanParams.width = if (isLandscape) (newW * 0.72).toInt() else (newW * 0.88).toInt()
            scanParams.height = if (isLandscape) (newH * 0.22).toInt() else (newH * 0.15).toInt()
            scanParams.x = ((newW - scanParams.width) / 2).coerceAtLeast(0)
            scanParams.y = if (isLandscape) (newH * 0.72).toInt() else (newH * 0.62).toInt()
            try {
                windowManager.updateViewLayout(scanBox, scanParams)
            } catch (_: Exception) {}
            lastText = ""
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "ACTION_STOP") {
            shutdownSafely()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            shutdownSafely()
            return START_NOT_STICKY
        }

        try {
            cleanupExcessCache()
            isServiceAlive = true
            startForegroundNotification()
            if (!::subtitleContainer.isInitialized) {
                setupFloatingWindows()
            }

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = manager.getMediaProjection(resultCode, data)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    shutdownSafely()
                }
            }, handler)

            val w = resources.displayMetrics.widthPixels.coerceAtLeast(1)
            val h = resources.displayMetrics.heightPixels.coerceAtLeast(1)
            updateVirtualDisplaySize(w, h)
            handler.removeCallbacks(scanLoop)
            handler.post(scanLoop)
        } catch (_: Exception) {
            shutdownSafely()
        }

        return START_NOT_STICKY
    }

    private fun cleanupExcessCache() {
        try {
            val oldDuplicateDir = File(filesDir, "sublive_kalici_diller")
            if (oldDuplicateDir.exists()) {
                oldDuplicateDir.deleteRecursively()
            }
            cacheDir.listFiles()?.forEach { file ->
                if (!file.name.contains("mlkit") && !file.name.contains("translate")) {
                    file.deleteRecursively()
                }
            }
        } catch (_: Exception) {}
    }

    private fun shutdownSafely() {
        if (!isServiceAlive && virtualDisplay == null) {
            try { stopSelf() } catch (_: Exception) {}
            return
        }
        isServiceAlive = false
        handler.removeCallbacksAndMessages(null)

        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null

        if (::subtitleContainer.isInitialized) {
            try { windowManager.removeView(subtitleContainer) } catch (_: Exception) {}
        }
        if (::scanBox.isInitialized) {
            try { windowManager.removeView(scanBox) } catch (_: Exception) {}
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}

        try { stopSelf() } catch (_: Exception) {}
    }

    private fun startForegroundNotification() {
        val channelId = "canli_ceviri_kanal"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "SubLive Altyazı", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("SubLive Hazır")
            .setContentText("Sarı çerçeveyi altyazıya hizalayıp ▶ tuşuna basın")
            .setSmallIcon(R.drawable.ic_launcher)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun updateVirtualDisplaySize(w: Int, h: Int) {
        val density = resources.displayMetrics.densityDpi
        currentDisplayW = w
        currentDisplayH = h

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = newReader

        if (virtualDisplay != null) {
            try {
                virtualDisplay?.surface = newReader.surface
                virtualDisplay?.resize(w, h, density)
            } catch (_: Exception) {}
        } else {
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "CanliCeviriEkran",
                w,
                h,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                null
            )
        }
        try { oldReader?.close() } catch (_: Exception) {}
    }

    private fun applySavedStyle() {
        if (!isServiceAlive || !::subtitleView.isInitialized) return
        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val isPro = prefs.getBoolean("is_pro", false)

        val size = if (isPro) prefs.getInt("text_size", 18).toFloat() else 18f
        val color = if (isPro) prefs.getInt("text_color", Color.WHITE) else Color.WHITE
        val alphaPercent = if (isPro) prefs.getInt("bg_alpha", 85) else 85
        val alphaByte = ((alphaPercent / 100.0) * 255).toInt().coerceIn(0, 255)

        subtitleView.textSize = size
        subtitleView.setTextColor(color)
        subtitleContainer.background = GradientDrawable().apply {
            setColor(Color.argb(alphaByte, 10, 15, 28))
            cornerRadius = 24f
            setStroke(2, Color.argb(90, 255, 255, 255))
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
                setColor(Color.argb(25, 255, 213, 79))
                setStroke(4, Color.argb(230, 255, 213, 79))
                cornerRadius = 16f
            }
            visibility = View.VISIBLE
        }

        val hintText = TextView(this).apply {
            text = "Altyazı Alanı (Sürükle / Boyutlandır)"
            textSize = 11f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(14, 6, 14, 6)
        }
        scanBox.addView(hintText)

        val resizeHandle = TextView(this).apply {
            text = "◢"
            textSize = 18f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(20, 12, 14, 8)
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
                        try { windowManager.updateViewLayout(scanBox, scanParams) } catch (_: Exception) {}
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
                        try { windowManager.updateViewLayout(scanBox, scanParams) } catch (_: Exception) {}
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
            setPadding(28, 16, 20, 16)
        }

        subtitleView = TextView(this).apply {
            text = "Sarı çerçeveyi ayarlayın ve başlatmak için ▶ basın"
            gravity = Gravity.CENTER
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        pauseBtn = TextView(this).apply {
            text = "▶"
            textSize = 22f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(22, 8, 14, 8)
            setOnClickListener {
                isPaused = !isPaused
                if (isPaused) {
                    text = "▶"
                    scanBox.visibility = View.VISIBLE
                    subtitleView.text = "Duraklatıldı — Sarı çerçeveyi ayarlayıp ▶ basın"
                    subtitleView.visibility = View.VISIBLE
                } else {
                    text = "⏸"
                    scanBox.visibility = View.INVISIBLE
                    lastText = ""
                    subtitleView.text = "Altyazı bekleniyor..."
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
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 48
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
                        subParams.y = (initialY + (event.rawY - initialTouchY).toInt()).coerceAtLeast(10)
                        try { windowManager.updateViewLayout(subtitleContainer, subParams) } catch (_: Exception) {}
                        return true
                    }
                }
                return false
            }
        })

        windowManager.addView(subtitleContainer, subParams)
        }
            private fun isMeaningfulText(text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.length < 2) return false
        val letterCount = cleaned.count { it.isLetter() }
        if (letterCount < 2) return false
        val letterRatio = letterCount.toFloat() / cleaned.replace(" ", "").length.coerceAtLeast(1)
        return letterRatio >= 0.45f
    }

    private fun extractCleanSingleLanguageLine(
        rawLines: List<String>,
        keepKorean: Boolean = false,
        keepJapanese: Boolean = false,
        keepChinese: Boolean = false,
        keepArabic: Boolean = false
    ): String {
        val filtered = rawLines.map { it.trim() }.filter { line ->
            if (!isMeaningfulText(line)) return@filter false
            when {
                keepKorean -> line.count { it in '\uAC00'..'\uD7AF' } >= 2
                keepJapanese -> line.count { it in '\u3040'..'\u30FF' } >= 2
                keepChinese -> line.count { it in '\u4E00'..'\u9FFF' } >= 2
                keepArabic -> line.count { it in '\u0600'..'\u06FF' } >= 2
                else -> line.count { it in 'A'..'Z' || it in 'a'..'z' } >= 2
            }
        }
        return (if (filtered.isNotEmpty()) filtered.joinToString(" ") else rawLines.joinToString(" "))
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun processLatestFrame() {
        if (!isServiceAlive || isProcessing) return
        val reader = imageReader ?: return

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        isProcessing = true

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

            val screenW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
            val screenH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
            val scaleX = imgW.toFloat() / screenW
            val scaleY = imgH.toFloat() / screenH

            val padX = (scanParams.width * 0.04f).toInt()
            val padY = (scanParams.height * 0.08f).toInt()

            val cropX = ((scanParams.x - padX) * scaleX).toInt().coerceIn(0, (imgW - 20).coerceAtLeast(0))
            val cropY = ((scanParams.y - padY) * scaleY).toInt().coerceIn(0, (imgH - 20).coerceAtLeast(0))
            val cropW = ((scanParams.width + padX * 2) * scaleX).toInt().coerceIn(20, (imgW - cropX).coerceAtLeast(20))
            val cropH = ((scanParams.height + padY * 2) * scaleY).toInt().coerceIn(20, (imgH - cropY).coerceAtLeast(20))

            val cropped = Bitmap.createBitmap(rawBitmap, cropX, cropY, cropW, cropH)
            rawBitmap.recycle()

            if (!isServiceAlive) {
                cropped.recycle()
                isProcessing = false
                return
            }

            val inputImage = InputImage.fromBitmap(cropped, 0)

            val tLatin = latinRecognizer.process(inputImage)
            val tKorean = koreanRecognizer.process(inputImage)
            val tJapanese = japaneseRecognizer.process(inputImage)
            val tChinese = chineseRecognizer.process(inputImage)
            val tArabic = arabicRecognizer.process(inputImage)

            Tasks.whenAllComplete(tLatin, tKorean, tJapanese, tChinese, tArabic)
                .addOnCompleteListener {
                    try {
                        if (isServiceAlive) {
                            val latinLines = if (tLatin.isSuccessful) tLatin.result.text.split("\n") else emptyList()
                            val korLines = if (tKorean.isSuccessful) tKorean.result.text.split("\n") else emptyList()
                            val japLines = if (tJapanese.isSuccessful) tJapanese.result.text.split("\n") else emptyList()
                            val chiLines = if (tChinese.isSuccessful) tChinese.result.text.split("\n") else emptyList()
                            val araLines = if (tArabic.isSuccessful) tArabic.result.text.split("\n") else emptyList()

                            val hasKor = korLines.joinToString("").count { it in '\uAC00'..'\uD7AF' } >= 2
                            val hasJap = japLines.joinToString("").count { it in '\u3040'..'\u30FF' } >= 2
                            val hasChi = chiLines.joinToString("").count { it in '\u4E00'..'\u9FFF' } >= 2
                            val hasAra = araLines.joinToString("").count { it in '\u0600'..'\u06FF' } >= 2

                            val bestText = when {
                                hasAra -> extractCleanSingleLanguageLine(araLines, keepArabic = true)
                                hasKor -> extractCleanSingleLanguageLine(korLines, keepKorean = true)
                                hasJap -> extractCleanSingleLanguageLine(japLines, keepJapanese = true)
                                hasChi -> extractCleanSingleLanguageLine(chiLines, keepChinese = true)
                                else -> extractCleanSingleLanguageLine(latinLines)
                            }

                            if (isMeaningfulText(bestText)) {
                                emptyCount = 0
                                autoDetectAndTranslate(bestText)
                            } else {
                                emptyCount++
                                if (emptyCount >= 2) {
                                    subtitleView.visibility = View.INVISIBLE
                                    lastText = ""
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { cropped.recycle() } catch (_: Exception) {}
                        isProcessing = false
                    }
                }
        } catch (_: Exception) {
            try { image.close() } catch (_: Exception) {}
            isProcessing = false
        }
    }

    private fun autoDetectAndTranslate(sourceText: String) {
        if (!isServiceAlive || sourceText == lastText) return
        lastText = sourceText

        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val tgt = prefs.getString("tgt", TranslateLanguage.TURKISH) ?: TranslateLanguage.TURKISH

        val scriptDetected = when {
            sourceText.count { it in '\u0600'..'\u06FF' } >= 2 -> TranslateLanguage.ARABIC
            sourceText.count { it in '\uAC00'..'\uD7AF' } >= 2 -> TranslateLanguage.KOREAN
            sourceText.count { it in '\u3040'..'\u30FF' } >= 2 -> TranslateLanguage.JAPANESE
            sourceText.count { it in '\u4E00'..'\u9FFF' } >= 2 -> TranslateLanguage.CHINESE
            sourceText.count { it in '\u0400'..'\u04FF' } >= 2 -> TranslateLanguage.RUSSIAN
            else -> null
        }

        if (scriptDetected != null) {
            translateWithPair(sourceText, scriptDetected, tgt)
            return
        }

        languageIdentifier.identifyLanguage(sourceText)
            .addOnSuccessListener { langCode ->
                if (!isServiceAlive) return@addOnSuccessListener
                val detectedSrc = if (langCode == "und") {
                    TranslateLanguage.ENGLISH
                } else {
                    TranslateLanguage.fromLanguageTag(langCode) ?: TranslateLanguage.ENGLISH
                }
                if (detectedSrc == tgt) {
                    displayResult(sourceText, sourceText)
                    return@addOnSuccessListener
                }
                translateWithPair(sourceText, detectedSrc, tgt)
            }
            .addOnFailureListener {
                if (isServiceAlive) translateWithPair(sourceText, TranslateLanguage.ENGLISH, tgt)
            }
    }

    private fun translateWithPair(text: String, src: String, tgt: String) {
        if (!isServiceAlive) return
        val key = "${src}_$tgt"
        val translator = translators.getOrPut(key) {
            val opts = TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
            Translation.getClient(opts)
        }

        if (downloadingModels.contains(key)) return
        downloadingModels.add(key)

        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                downloadingModels.remove(key)
                if (!isServiceAlive) return@addOnSuccessListener
                translator.translate(text).addOnSuccessListener { translated ->
                    if (isServiceAlive) {
                        displayResult(text, translated)
                    }
                }
            }
            .addOnFailureListener {
                downloadingModels.remove(key)
                if (isServiceAlive) {
                    subtitleView.text = "Dil paketi indirilemedi (İnterneti kontrol edin)"
                    subtitleView.visibility = View.VISIBLE
                }
            }
    }

    private fun displayResult(original: String, translated: String) {
        val prefs = getSharedPreferences("ceviri_ayar", Context.MODE_PRIVATE)
        val isPro = prefs.getBoolean("is_pro", false)
        val isBilingual = isPro && prefs.getBoolean("bilingual_mode", false)

        subtitleView.text = if (isBilingual && original != translated) {
            "$original\n$translated"
        } else {
            translated
        }
        subtitleView.visibility = View.VISIBLE

        if (isPro && translated.length >= 3) {
            saveToHistory(prefs, translated)
        }
    }

    private fun saveToHistory(prefs: android.content.SharedPreferences, line: String) {
        val current = prefs.getString("history_list", "") ?: ""
        val list = current.split("|||").filter { it.isNotBlank() }.toMutableList()
        if (list.lastOrNull() != line) {
            list.add(line)
            if (list.size > 30) list.removeAt(0)
            prefs.edit().putString("history_list", list.joinToString("|||")).apply()
        }
    }

    override fun onDestroy() {
        isServiceAlive = false
        super.onDestroy()
    }
}
