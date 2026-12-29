package com.screenvoice.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var tts: TextToSpeech
    private lateinit var status: TextView
    private var ready = false
    private val prefs by lazy { getSharedPreferences("screen_voice", MODE_PRIVATE) }
    private val speeds = listOf(0.8f, 1f, 1.25f, 1.5f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) { result ->
            ready = result == TextToSpeech.SUCCESS
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun label(value: String, size: Float) = TextView(this).apply {
            text = value
            textSize = size
            column.addView(this)
        }
        fun button(title: () -> String, tap: () -> Unit) = Button(this).apply {
            text = title()
            setOnClickListener { tap(); text = title() }
            column.addView(this)
        }
        fun onOff(key: String, default: Boolean) = if (prefs.getBoolean(key, default)) "ON" else "OFF"
        fun flip(key: String, default: Boolean) =
            prefs.edit().putBoolean(key, !prefs.getBoolean(key, default)).apply()

        label("Screen Voice", 26f)
        status = label("", 16f)
        button({ "1. Turn on in Accessibility" }) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button({ "Automatic reading: " + onOff("auto_read", false) }) { flip("auto_read", false) }
        button({ "Floating buttons: " + onOff("buttons", true) }) {
            flip("buttons", true)
            ScreenReaderService.instance?.showButtons()
        }
        button({ "Speed: ${prefs.getFloat("rate", 1f)}x" }) {
            val current = prefs.getFloat("rate", 1f)
            val currentIndex = speeds.indexOf(current).let { if (it < 0) 1 else it }
            val next = speeds[(currentIndex + 1) % speeds.size]
            prefs.edit().putFloat("rate", next).apply()
            say("This is the new speed.")
        }
        val depths = listOf(1f, 0.85f, 0.7f)
        fun depthIndex() = depths.indexOf(prefs.getFloat("pitch", 1f)).coerceAtLeast(0)
        button({ "Voice depth: " + listOf("Normal", "Deep", "Deeper")[depthIndex()] }) {
            prefs.edit().putFloat("pitch", depths[(depthIndex() + 1) % 3]).apply()
            say("This is the new voice depth.")
        }
        button({ "Change voice (tap until you like it)" }) { nextVoice() }
        button({ "Test voice" }) { say("Hello. I am ready to read your study notes.") }
        label(
            "\nHow to use: open your study page, then tap ▶ to read, ⏸ to pause or resume, and ■ to stop.\n\n" +
            "If Android says \"Restricted setting\": open Settings > Apps > Screen Voice > ⋮ > " +
            "Allow restricted settings, then try step 1 again.", 15f
        )
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(column)
        })
    }

    override fun onResume() {
        super.onResume()
        status.text = if (ScreenReaderService.instance != null) "Reader is ON" else "Reader is OFF"
    }

    private fun say(message: String) {
        if (!ready) {
            Toast.makeText(this, "Voice engine not ready. Try again.", Toast.LENGTH_SHORT).show()
            return
        }
        tts.applySettings(prefs)
        tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "test")
    }

    private fun nextVoice() {
        val voices = if (ready) tts.voices.orEmpty().filter {
            it.locale.language == Locale.getDefault().language && !it.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features
        }.sortedBy { it.name } else emptyList()
        if (voices.isEmpty()) return say("No other offline voices are installed.")
        val index = (voices.indexOfFirst { it.name == prefs.getString("voice", null) } + 1) % voices.size
        prefs.edit().putString("voice", voices[index].name).apply()
        say("This is voice ${index + 1} of ${voices.size}.")
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }
}

internal fun TextToSpeech.applySettings(prefs: SharedPreferences) {
    val languageResult = setLanguage(Locale.getDefault())
    if (languageResult < TextToSpeech.LANG_AVAILABLE) {
        setLanguage(Locale.US)
    }
    prefs.getString("voice", null)?.let { savedName ->
        voices?.firstOrNull { it.name == savedName }?.let { voice = it }
    }
    setPitch(prefs.getFloat("pitch", 1.0f))
    setSpeechRate(prefs.getFloat("rate", 1.0f).coerceIn(0.5f, 2.0f))
}

class ScreenReaderService : AccessibilityService() {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastLines = emptySet<String>()
    private var queue = emptyList<String>()
    @Volatile private var position = 0
    private var paused = false
    private var autoPending = false
    private var floatingBar: LinearLayout? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("screen_voice", MODE_PRIVATE) }

    private val autoReadTask: Runnable = Runnable { autoRead() }

    private fun autoRead() {
        autoPending = false
        if (paused || !prefs.getBoolean("auto_read", false)) return
        // Wait for the current reading to finish, then read what is new.
        if (tts?.isSpeaking == true) return scheduleAutoRead()
        val lines = readVisibleScreenText()
        val fresh = lines.filterNot { it in lastLines }
        if (lines.isNotEmpty()) lastLines = lines.toSet()
        if (fresh.isNotEmpty()) speak(fresh)
    }

    // Not restarted by each new event, so animated pages can't postpone it forever.
    private fun scheduleAutoRead() {
        if (autoPending) return
        autoPending = true
        mainHandler.postDelayed(autoReadTask, 1200L)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Required for AccessibilityService.windows to expose interactive app windows.
        // The service XML must also declare canRetrieveWindowContent="true".
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        instance = this
        tts = TextToSpeech(this) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { position = id.toInt() }
            override fun onDone(id: String) {}
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) {}
        })
        showButtons()
    }

    fun showButtons() {
        removeFloatingBar()
        if (!prefs.getBoolean("buttons", true)) return

        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0.92f
        }

        fun addControl(symbol: String, description: String, action: () -> Unit) {
            view.addView(Button(this).apply {
                text = symbol
                contentDescription = description
                minWidth = 0
                minimumWidth = 0
                setOnClickListener { action() }
            })
        }

        addControl("▶", "Read screen aloud") { readScreen() }
        addControl("⏸", "Pause or resume") { togglePause() }
        addControl("■", "Stop reading aloud") { stopReading() }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(view, params)
            floatingBar = view
        } catch (_: Exception) {
            floatingBar = null
            toast("Could not display the floating controls")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!prefs.getBoolean("auto_read", false)) return
        if (event.packageName?.toString() == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                scheduleAutoRead()
            }
        }
    }

    private fun readVisibleScreenText(): List<String> {
        val appWindows = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }
        val activeWindow = appWindows.firstOrNull { it.isActive } ?: appWindows.firstOrNull()
        val rootNode = activeWindow?.root
            ?: rootInActiveWindow
            ?: return emptyList()

        val collected = mutableListOf<String>()
        collectText(rootNode, collected, 0)
        return collected
    }

    private fun collectText(
        node: AccessibilityNodeInfo?,
        output: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > 60 || output.size >= 500) return

        if (node.isVisibleToUser && !node.isPassword) {
            val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription
                    ?.takeIf { !node.isClickable }
                    ?.toString()
                    ?.trim()

            if (!text.isNullOrBlank() && output.lastOrNull() != text) output.add(text)
        }

        for (index in 0 until node.childCount) {
            if (output.size >= 500) break
            collectText(node.getChild(index), output, depth + 1)
        }
    }

    private fun readScreen() {
        val lines = readVisibleScreenText()
        if (lines.isEmpty()) return toast("No readable text found on this screen")
        lastLines = lines.toSet()
        speak(lines)
    }

    private fun speak(lines: List<String>) {
        // One sentence per item, so resume restarts at the right sentence.
        queue = lines.flatMap { it.split(Regex("(?<=[.!?])\\s+")) }
            .flatMap { it.chunked(3500) }
            .filter { it.isNotBlank() }
        position = 0
        paused = false
        play()
    }

    private fun play() {
        val engine = tts
        if (!ttsReady || engine == null) return toast("The voice engine is not ready yet")
        engine.stop()
        engine.applySettings(prefs)
        for (i in position until queue.size) {
            engine.speak(queue[i], TextToSpeech.QUEUE_ADD, null, i.toString())
        }
    }

    private fun togglePause() {
        if (paused) {
            paused = false
            play()
        } else if (tts?.isSpeaking == true) {
            paused = true
            tts?.stop()
        }
    }

    private fun stopReading() {
        mainHandler.removeCallbacks(autoReadTask)
        autoPending = false
        paused = false
        queue = emptyList()
        tts?.stop()
    }

    private fun removeFloatingBar() {
        val oldBar = floatingBar ?: return
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager)
                .removeViewImmediate(oldBar)
        } catch (_: Exception) {
            // The system may already have removed the accessibility overlay.
        } finally {
            floatingBar = null
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onInterrupt() {
        stopReading()
    }

    override fun onDestroy() {
        stopReading()
        tts?.shutdown()
        tts = null
        ttsReady = false
        removeFloatingBar()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: ScreenReaderService? = null
            private set
    }
}
