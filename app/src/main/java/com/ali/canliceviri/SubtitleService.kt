package com.ali.canliceviri

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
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

class SubtitleService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleView: TextView
    private var translator: Translator? = null
    private var currentSrc = ""
    private var currentTgt = ""
    private var lastText = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        setupFloatingWindow()
        refreshTranslator()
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
            y = 160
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
        val root = rootInActiveWindow ?: return
        val screenHeight = resources.displayMetrics.heightPixels
        val candidates = mutableListOf<String>()
        collectSubtitleNodes(root, screenHeight, candidates)

        val candidate = candidates.maxByOrNull { it.length } ?: return
        if (candidate == lastText || candidate.length < 3) return
        lastText = candidate

        refreshTranslator()
        translator?.translate(candidate)
            ?.addOnSuccessListener { translated ->
                subtitleView.text = translated
            }
    }

    private fun collectSubtitleNodes(node: AccessibilityNodeInfo?, screenHeight: Int, out: MutableList<String>) {
        if (node == null) return
        val txt = node.text?.toString()?.trim()
        if (!txt.isNullOrEmpty() && txt != subtitleView.text.toString() && !txt.contains("Altyazı bekleniyor")) {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (rect.top > screenHeight * 0.25 && rect.bottom < screenHeight * 0.92 && txt.contains(" ")) {
                out.add(txt)
            }
        }
        for (i in 0 until node.childCount) {
            collectSubtitleNodes(node.getChild(i), screenHeight, out)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (::subtitleView.isInitialized) windowManager.removeView(subtitleView)
        translator?.close()
    }
}
