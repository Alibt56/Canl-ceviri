package com.ali.canliceviri

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class SubtitleService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleView: TextView
    private var translator: Translator? = null
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val handler = Handler(Looper.getMainLooper())
    private var currentSrc = ""
    private var currentTgt = ""
    private var lastText = ""
    private var isScanning = false

    private val ocrLoop = object : Runnable {
        override fun run() {
            captureAndReadScreen()
            handler.postDelayed(this, 1200)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        setupFloatingWindow()
        refreshTranslator()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            handler.post(ocrLoop)
        }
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
            text = "Altyazı bekleniyor... (Sürükleyerek taşıyabilirsiniz)"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#D9000000"))
            setPadding(32, 20, 32, 20)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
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
                        return true
                    }
                }
                return false
            }
        })

        windowManager.addView(subtitleView, params)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val candidates = mutableListOf<String>()
        windows.forEach { window ->
            collectSubtitleNodes(window.root, candidates)
        }
        if (candidates.isEmpty()) {
            collectSubtitleNodes(rootInActiveWindow, candidates)
        }

        val candidate = candidates.maxByOrNull { it.length } ?: return
        translateAndShow(candidate)
    }

    private fun collectSubtitleNodes(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        val raw = node.text?.toString()?.trim()
            ?: node.contentDescription?.toString()?.trim()

        if (!raw.isNullOrEmpty() &&
            raw != subtitleView.text.toString() &&
            !raw.contains("Altyazı bekleniyor") &&
            raw.length in 4..250 &&
            raw.contains(" ")
        ) {
            out.add(raw)
        }
        for (i in 0 until node.childCount) {
            collectSubtitleNodes(node.getChild(i), out)
        }
    }

    private fun captureAndReadScreen() {
        if (isScanning || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        isScanning = true

        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val hwBitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                screenshot.hardwareBuffer.close()
                if (hwBitmap == null) {
                    isScanning = false
                    return
                }
                val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                hwBitmap.recycle()

                val h = softBitmap.height
                val w = softBitmap.width
                val cropTop = (h * 0.62).toInt()
                val cropHeight = (h * 0.28).toInt()
                val cropped = Bitmap.createBitmap(softBitmap, 0, cropTop, w, cropHeight)
                softBitmap.recycle()

                val image = InputImage.fromBitmap(cropped, 0)
                textRecognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        val detected = visionText.text.replace("\n", " ").trim()
                        if (detected.length >= 4 && detected.contains(" ")) {
                            translateAndShow(detected)
                        }
                    }
                    .addOnCompleteListener {
                        cropped.recycle()
                        isScanning = false
                    }
            }

            override fun onFailure(errorCode: Int) {
                isScanning = false
            }
        })
    }

    private fun translateAndShow(sourceText: String) {
        if (sourceText == lastText) return
        lastText = sourceText
        refreshTranslator()
        translator?.translate(sourceText)
            ?.addOnSuccessListener { translated ->
                subtitleView.text = translated
            }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(ocrLoop)
        if (::subtitleView.isInitialized) windowManager.removeView(subtitleView)
        translator?.close()
        textRecognizer.close()
    }
}
