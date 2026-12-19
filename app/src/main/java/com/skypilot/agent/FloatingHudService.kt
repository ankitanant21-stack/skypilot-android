package com.skypilot.agent

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class FloatingHudService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var annotationView: OverlayAnnotationView
    private lateinit var hudContainer: LinearLayout
    private lateinit var hudParams: WindowManager.LayoutParams
    private lateinit var statusLabel: TextView
    private lateinit var inputField: EditText
    private lateinit var micBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var wakeBtn: TextView
    private lateinit var voiceToggleBtn: TextView
    private lateinit var confirmRow: LinearLayout
    private lateinit var confirmPrompt: TextView

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var agentJob: Job? = null
    private var wakeRestartJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var isListening = false
    private var wakeModeEnabled = false
    private var awaitingCommandAfterWake = false
    private var voiceRepliesEnabled = true

    private val steeringQueue = mutableListOf<String>()
    private var pendingConfirm: CompletableDeferred<Boolean>? = null

    private val wakeRegex = Regex(
        """^\s*(hi|hey|hello|ok|okay)\s+(sky\s*pilot|skypilot|pilot)\b[,\s]*""",
        RegexOption.IGNORE_CASE
    )

    private val killSwitchRegex = Regex(
        """\b(kill\s*switch|killswitch|emergency\s*stop|self\s*destruct|terminate\s*skypilot|shut\s*down\s*skypilot)\b""",
        RegexOption.IGNORE_CASE
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(101, buildNotification())
        initTts()
        attachAnnotationLayer()
        attachFloatingHud()
        AgentBus.isHudRunning.value = true
    }

    override fun onDestroy() {
        super.onDestroy()
        wakeModeEnabled = false
        wakeRestartJob?.cancel()
        stopCurrentTask()
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        runCatching { windowManager.removeView(hudContainer) }
        runCatching { windowManager.removeView(annotationView) }
        scope.cancel()
        AgentBus.isHudRunning.value = false
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.05f)
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId == "wake_reply") {
                    scope.launch {
                        awaitingCommandAfterWake = true
                        startListeningInternal()
                    }
                } else if (utteranceId != "killswitch" && wakeModeEnabled && agentJob?.isActive != true) {
                    scheduleWakeListen(450L)
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != "killswitch" && wakeModeEnabled) scheduleWakeListen(700L)
            }
        })
    }

    private fun speak(message: String, utteranceId: String = "status") {
        if (!voiceRepliesEnabled || !ttsReady || message.isBlank()) {
            if (utteranceId == "wake_reply") {
                awaitingCommandAfterWake = true
                startListeningInternal()
            }
            return
        }
        if (isListening) {
            speechRecognizer?.cancel()
            isListening = false
            micBtn.text = "🎤"
        }
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun triggerKillSwitch() {
        wakeModeEnabled = false
        awaitingCommandAfterWake = false
        wakeRestartJob?.cancel()
        pendingConfirm?.complete(false)
        agentJob?.cancel()
        agentJob = null
        if (isListening) {
            runCatching { speechRecognizer?.cancel() }
            isListening = false
        }
        annotationView.clearAll()
        statusLabel.text = "KILLSWITCH ACTIVATED — shutting down..."
        stopBtn.visibility = View.GONE
        confirmRow.visibility = View.GONE

        speak("Killswitch activated. Shutting down and revoking permissions.", utteranceId = "killswitch")

        runCatching { AgentBus.accessibilityService?.disableSelf() }
        AgentBus.accessibilityService = null
        AgentBus.isAccessibilityConnected.value = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                revokeSelfPermissionsOnKill(
                    listOf(
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS
                    )
                )
            }
        }

        scope.launch {
            delay(1500L)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            Process.killProcess(Process.myPid())
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "skypilot_hud"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "SkyPilot Floating HUD", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("SkyPilot is active")
            .setContentText("Say 'Hi SkyPilot' or 'Killswitch' anytime.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
    }

    private fun attachAnnotationLayer() {
        annotationView = OverlayAnnotationView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(annotationView, params)
    }

    private fun setHudFocusable(focusable: Boolean) {
        if (!::hudParams.isInitialized || !hudContainer.isAttachedToWindow) return
        val newFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        if (hudParams.flags != newFlags) {
            hudParams.flags = newFlags
            windowManager.updateViewLayout(hudContainer, hudParams)
        }
    }

    private fun attachFloatingHud() {
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        hudContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 10.dp(), 14.dp(), 10.dp())
            background = GradientDrawable().apply {
                setColor(Color.argb(238, 15, 23, 42))
                cornerRadius = 24f * dp
                setStroke(2, Color.parseColor("#38BDF8"))
            }
            elevation = 12f * dp
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusLabel = TextView(this).apply {
            text = "SkyPilot ready — tap 👂 for 'Hi SkyPilot'"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        wakeBtn = TextView(this).apply {
            text = "👂"
            textSize = 16f
            alpha = 0.45f
            setPadding(8.dp(), 2.dp(), 8.dp(), 2.dp())
            setOnClickListener { toggleWakeMode() }
        }

        voiceToggleBtn = TextView(this).apply {
            text = "🔊"
            textSize = 16f
            setPadding(6.dp(), 2.dp(), 8.dp(), 2.dp())
            setOnClickListener {
                voiceRepliesEnabled = !voiceRepliesEnabled
                text = if (voiceRepliesEnabled) "🔊" else "🔇"
                if (!voiceRepliesEnabled) tts?.stop()
            }
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            setPadding(8.dp(), 2.dp(), 4.dp(), 2.dp())
            setOnClickListener { stopSelf() }
        }

        topRow.addView(statusLabel)
        topRow.addView(wakeBtn)
        topRow.addView(voiceToggleBtn)
        topRow.addView(closeBtn)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6.dp(), 0, 0)
        }

        inputField = EditText(this).apply {
            hint = "Tell SkyPilot what to do..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 14f * dp
            }
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    setHudFocusable(true)
                    v.requestFocus()
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitPrompt(text.toString())
                    true
                } else false
            }
        }

        micBtn = Button(this).apply {
            text = "🎤"
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            setOnClickListener { toggleVoice() }
        }

        val goBtn = Button(this).apply {
            text = "▶"
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            setOnClickListener { submitPrompt(inputField.text.toString()) }
        }

        stopBtn = Button(this).apply {
            text = "STOP"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#DC2626"))
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            visibility = View.GONE
            setOnClickListener { stopCurrentTask() }
        }

        inputRow.addView(inputField)
        inputRow.addView(micBtn)
        inputRow.addView(goBtn)
        inputRow.addView(stopBtn)

        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(), 0, 0)
            visibility = View.GONE
        }
        confirmPrompt = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE047"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val allowBtn = Button(this).apply {
            text = "Allow"
            textSize = 11f
            setOnClickListener { resolveConfirmation(true) }
        }
        val denyBtn = Button(this).apply {
            text = "Cancel"
            textSize = 11f
            setOnClickListener { resolveConfirmation(false) }
        }
        confirmRow.addView(confirmPrompt)
        confirmRow.addView(allowBtn)
        confirmRow.addView(denyBtn)

        hudContainer.addView(topRow)
        hudContainer.addView(inputRow)
        hudContainer.addView(confirmRow)

        hudParams = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 32.dp()
        }

        var startY = 0
        var touchY = 0f
        topRow.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = hudParams.y
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    hudParams.y = (startY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                    windowManager.updateViewLayout(hudContainer, hudParams)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(hudContainer, hudParams)
    }

    private fun toggleWakeMode() {
        wakeModeEnabled = !wakeModeEnabled
        wakeBtn.alpha = if (wakeModeEnabled) 1.0f else 0.45f
        if (wakeModeEnabled) {
            statusLabel.text = "Wake mode ON — say 'Hi SkyPilot'"
            speak("Wake mode on. Say Hi SkyPilot anytime.")
        } else {
            wakeRestartJob?.cancel()
            awaitingCommandAfterWake = false
            if (isListening) {
                speechRecognizer?.cancel()
                isListening = false
                micBtn.text = "🎤"
            }
            statusLabel.text = "Wake mode OFF"
        }
    }

    private fun scheduleWakeListen(delayMs: Long) {
        wakeRestartJob?.cancel()
        if (!wakeModeEnabled) return
        wakeRestartJob = scope.launch {
            delay(delayMs)
            if (wakeModeEnabled && !isListening && agentJob?.isActive != true) {
                startListeningInternal()
            }
        }
    }

    private fun hideKeyboardAndReleaseFocus() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(inputField.windowToken, 0)
        inputField.clearFocus()
        setHudFocusable(false)
    }

    private fun toggleVoice() {
        if (isListening) {
            speechRecognizer?.stopListening()
            isListening = false
            awaitingCommandAfterWake = false
            micBtn.text = "🎤"
            return
        }
        awaitingCommandAfterWake = true
        startListeningInternal()
    }

    private fun startListeningInternal() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusLabel.text = "Voice recognition unavailable on device"
            return
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        statusLabel.text = if (awaitingCommandAfterWake) {
                            "Listening for your command..."
                        } else {
                            "Listening for 'Hi SkyPilot'..."
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListening = false
                        micBtn.text = "🎤"
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        handleSpokenText(spoken)
                    }

                    override fun onError(error: Int) {
                        isListening = false
                        micBtn.text = "🎤"
                        if (wakeModeEnabled && agentJob?.isActive != true) {
                            awaitingCommandAfterWake = false
                            scheduleWakeListen(900L)
                        } else {
                            statusLabel.text = "Voice error ($error) — tap 🎤 again"
                        }
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        isListening = true
        micBtn.text = "⏹"
        speechRecognizer?.startListening(intent)
    }

    private fun handleSpokenText(spoken: String) {
        if (spoken.isEmpty()) {
            if (wakeModeEnabled) scheduleWakeListen(600L)
            return
        }

        if (killSwitchRegex.containsMatchIn(spoken)) {
            triggerKillSwitch()
            return
        }

        val wakeMatch = wakeRegex.find(spoken)
        if (wakeMatch != null) {
            val remainder = spoken.substring(wakeMatch.range.last + 1).trim()
            if (remainder.isEmpty()) {
                statusLabel.text = "Hi! I'm listening..."
                speak("Hi! I'm listening. What would you like me to do?", utteranceId = "wake_reply")
            } else {
                awaitingCommandAfterWake = false
                speak("On it!")
                submitPrompt(remainder)
            }
            return
        }

        if (awaitingCommandAfterWake || !wakeModeEnabled) {
            awaitingCommandAfterWake = false
            submitPrompt(spoken)
        } else {
            scheduleWakeListen(500L)
        }
    }

    private fun submitPrompt(raw: String) {
        val prompt = raw.trim()
        if (prompt.isEmpty()) return
        inputField.setText("")
        hideKeyboardAndReleaseFocus()

        if (killSwitchRegex.containsMatchIn(prompt)) {
            triggerKillSwitch()
            return
        }

        if (agentJob?.isActive == true) {
            steeringQueue.add(prompt)
            statusLabel.text = "Steering: $prompt"
            speak("Got it, adjusting.")
            return
        }

        startAgentLoop(prompt)
    }

    private fun startAgentLoop(goal: String) {
        val apiKey = AgentPrefs.getApiKey(this)
        if (apiKey.isBlank()) {
            statusLabel.text = "Set your Gemini API key in SkyPilot app first"
            speak("Please set your Gemini API key in SkyPilot first.")
            return
        }
        val acc = AgentBus.accessibilityService
        if (acc == null) {
            statusLabel.text = "Enable SkyPilot Accessibility Service first"
            speak("Please enable SkyPilot Accessibility Service first.")
            return
        }

        wakeRestartJob?.cancel()
        


cd ~/skypilot-android && cat << 'EOF' > app/src/main/java/com/skypilot/agent/FloatingHudService.kt
package com.skypilot.agent

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class FloatingHudService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var annotationView: OverlayAnnotationView
    private lateinit var hudContainer: LinearLayout
    private lateinit var hudParams: WindowManager.LayoutParams
    private lateinit var statusLabel: TextView
    private lateinit var inputField: EditText
    private lateinit var micBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var wakeBtn: TextView
    private lateinit var voiceToggleBtn: TextView
    private lateinit var confirmRow: LinearLayout
    private lateinit var confirmPrompt: TextView

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var agentJob: Job? = null
    private var wakeRestartJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var isListening = false
    private var wakeModeEnabled = false
    private var awaitingCommandAfterWake = false
    private var voiceRepliesEnabled = true

    private val steeringQueue = mutableListOf<String>()
    private var pendingConfirm: CompletableDeferred<Boolean>? = null

    private val wakeRegex = Regex(
        """^\s*(hi|hey|hello|ok|okay)\s+(sky\s*pilot|skypilot|pilot)\b[,\s]*""",
        RegexOption.IGNORE_CASE
    )

    private val killSwitchRegex = Regex(
        """\b(kill\s*switch|killswitch|emergency\s*stop|self\s*destruct|terminate\s*skypilot|shut\s*down\s*skypilot)\b""",
        RegexOption.IGNORE_CASE
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(101, buildNotification())
        initTts()
        attachAnnotationLayer()
        attachFloatingHud()
        AgentBus.isHudRunning.value = true
    }

    override fun onDestroy() {
        super.onDestroy()
        wakeModeEnabled = false
        wakeRestartJob?.cancel()
        stopCurrentTask()
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        runCatching { windowManager.removeView(hudContainer) }
        runCatching { windowManager.removeView(annotationView) }
        scope.cancel()
        AgentBus.isHudRunning.value = false
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.05f)
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId == "wake_reply") {
                    scope.launch {
                        awaitingCommandAfterWake = true
                        startListeningInternal()
                    }
                } else if (utteranceId != "killswitch" && wakeModeEnabled && agentJob?.isActive != true) {
                    scheduleWakeListen(450L)
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != "killswitch" && wakeModeEnabled) scheduleWakeListen(700L)
            }
        })
    }

    private fun speak(message: String, utteranceId: String = "status") {
        if (!voiceRepliesEnabled || !ttsReady || message.isBlank()) {
            if (utteranceId == "wake_reply") {
                awaitingCommandAfterWake = true
                startListeningInternal()
            }
            return
        }
        if (isListening) {
            speechRecognizer?.cancel()
            isListening = false
            micBtn.text = "🎤"
        }
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun triggerKillSwitch() {
        wakeModeEnabled = false
        awaitingCommandAfterWake = false
        wakeRestartJob?.cancel()
        pendingConfirm?.complete(false)
        agentJob?.cancel()
        agentJob = null
        if (isListening) {
            runCatching { speechRecognizer?.cancel() }
            isListening = false
        }
        annotationView.clearAll()
        statusLabel.text = "KILLSWITCH ACTIVATED — shutting down..."
        stopBtn.visibility = View.GONE
        confirmRow.visibility = View.GONE

        speak("Killswitch activated. Shutting down and revoking permissions.", utteranceId = "killswitch")

        runCatching { AgentBus.accessibilityService?.disableSelf() }
        AgentBus.accessibilityService = null
        AgentBus.isAccessibilityConnected.value = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                revokeSelfPermissionsOnKill(
                    listOf(
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS
                    )
                )
            }
        }

        scope.launch {
            delay(1500L)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            Process.killProcess(Process.myPid())
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "skypilot_hud"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "SkyPilot Floating HUD", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("SkyPilot is active")
            .setContentText("Say 'Hi SkyPilot' or 'Killswitch' anytime.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
    }

    private fun attachAnnotationLayer() {
        annotationView = OverlayAnnotationView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(annotationView, params)
    }

    private fun setHudFocusable(focusable: Boolean) {
        if (!::hudParams.isInitialized || !hudContainer.isAttachedToWindow) return
        val newFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        if (hudParams.flags != newFlags) {
            hudParams.flags = newFlags
            windowManager.updateViewLayout(hudContainer, hudParams)
        }
    }

    private fun attachFloatingHud() {
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        hudContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 10.dp(), 14.dp(), 10.dp())
            background = GradientDrawable().apply {
                setColor(Color.argb(238, 15, 23, 42))
                cornerRadius = 24f * dp
                setStroke(2, Color.parseColor("#38BDF8"))
            }
            elevation = 12f * dp
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusLabel = TextView(this).apply {
            text = "SkyPilot ready — tap 👂 for 'Hi SkyPilot'"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        wakeBtn = TextView(this).apply {
            text = "👂"
            textSize = 16f
            alpha = 0.45f
            setPadding(8.dp(), 2.dp(), 8.dp(), 2.dp())
            setOnClickListener { toggleWakeMode() }
        }

        voiceToggleBtn = TextView(this).apply {
            text = "🔊"
            textSize = 16f
            setPadding(6.dp(), 2.dp(), 8.dp(), 2.dp())
            setOnClickListener {
                voiceRepliesEnabled = !voiceRepliesEnabled
                text = if (voiceRepliesEnabled) "🔊" else "🔇"
                if (!voiceRepliesEnabled) tts?.stop()
            }
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            setPadding(8.dp(), 2.dp(), 4.dp(), 2.dp())
            setOnClickListener { stopSelf() }
        }

        topRow.addView(statusLabel)
        topRow.addView(wakeBtn)
        topRow.addView(voiceToggleBtn)
        topRow.addView(closeBtn)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6.dp(), 0, 0)
        }

        inputField = EditText(this).apply {
            hint = "Tell SkyPilot what to do..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 14f * dp
            }
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    setHudFocusable(true)
                    v.requestFocus()
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitPrompt(text.toString())
                    true
                } else false
            }
        }

        micBtn = Button(this).apply {
            text = "🎤"
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            setOnClickListener { toggleVoice() }
        }

        val goBtn = Button(this).apply {
            text = "▶"
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            setOnClickListener { submitPrompt(inputField.text.toString()) }
        }

        stopBtn = Button(this).apply {
            text = "STOP"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#DC2626"))
            minWidth = 0
            minimumWidth = 0
            setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
            visibility = View.GONE
            setOnClickListener { stopCurrentTask() }
        }

        inputRow.addView(inputField)
        inputRow.addView(micBtn)
        inputRow.addView(goBtn)
        inputRow.addView(stopBtn)

        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(), 0, 0)
            visibility = View.GONE
        }
        confirmPrompt = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE047"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val allowBtn = Button(this).apply {
            text = "Allow"
            textSize = 11f
            setOnClickListener { resolveConfirmation(true) }
        }
        val denyBtn = Button(this).apply {
            text = "Cancel"
            textSize = 11f
            setOnClickListener { resolveConfirmation(false) }
        }
        confirmRow.addView(confirmPrompt)
        confirmRow.addView(allowBtn)
        confirmRow.addView(denyBtn)

        hudContainer.addView(topRow)
        hudContainer.addView(inputRow)
        hudContainer.addView(confirmRow)

        hudParams = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 32.dp()
        }

        var startY = 0
        var touchY = 0f
        topRow.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = hudParams.y
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    hudParams.y = (startY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                    windowManager.updateViewLayout(hudContainer, hudParams)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(hudContainer, hudParams)
    }

    private fun toggleWakeMode() {
        wakeModeEnabled = !wakeModeEnabled
        wakeBtn.alpha = if (wakeModeEnabled) 1.0f else 0.45f
        if (wakeModeEnabled) {
            statusLabel.text = "Wake mode ON — say 'Hi SkyPilot'"
            speak("Wake mode on. Say Hi SkyPilot anytime.")
        } else {
            wakeRestartJob?.cancel()
            awaitingCommandAfterWake = false
            if (isListening) {
                speechRecognizer?.cancel()
                isListening = false
                micBtn.text = "🎤"
            }
            statusLabel.text = "Wake mode OFF"
        }
    }

    private fun scheduleWakeListen(delayMs: Long) {
        wakeRestartJob?.cancel()
        if (!wakeModeEnabled) return
        wakeRestartJob = scope.launch {
            delay(delayMs)
            if (wakeModeEnabled && !isListening && agentJob?.isActive != true) {
                startListeningInternal()
            }
        }
    }

    private fun hideKeyboardAndReleaseFocus() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(inputField.windowToken, 0)
        inputField.clearFocus()
        setHudFocusable(false)
    }

    private fun toggleVoice() {
        if (isListening) {
            speechRecognizer?.stopListening()
            isListening = false
            awaitingCommandAfterWake = false
            micBtn.text = "🎤"
            return
        }
        awaitingCommandAfterWake = true
        startListeningInternal()
    }

    private fun startListeningInternal() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusLabel.text = "Voice recognition unavailable on device"
            return
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        statusLabel.text = if (awaitingCommandAfterWake) {
                            "Listening for your command..."
                        } else {
                            "Listening for 'Hi SkyPilot'..."
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListening = false
                        micBtn.text = "🎤"
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        handleSpokenText(spoken)
                    }

                    override fun onError(error: Int) {
                        isListening = false
                        micBtn.text = "🎤"
                        if (wakeModeEnabled && agentJob?.isActive != true) {
                            awaitingCommandAfterWake = false
                            scheduleWakeListen(900L)
                        } else {
                            statusLabel.text = "Voice error ($error) — tap 🎤 again"
                        }
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        isListening = true
        micBtn.text = "⏹"
        speechRecognizer?.startListening(intent)
    }

    private fun handleSpokenText(spoken: String) {
        if (spoken.isEmpty()) {
            if (wakeModeEnabled) scheduleWakeListen(600L)
            return
        }

        if (killSwitchRegex.containsMatchIn(spoken)) {
            triggerKillSwitch()
            return
        }

        val wakeMatch = wakeRegex.find(spoken)
        if (wakeMatch != null) {
            val remainder = spoken.substring(wakeMatch.range.last + 1).trim()
            if (remainder.isEmpty()) {
                statusLabel.text = "Hi! I'm listening..."
                speak("Hi! I'm listening. What would you like me to do?", utteranceId = "wake_reply")
            } else {
                awaitingCommandAfterWake = false
                speak("On it!")
                submitPrompt(remainder)
            }
            return
        }

        if (awaitingCommandAfterWake || !wakeModeEnabled) {
            awaitingCommandAfterWake = false
            submitPrompt(spoken)
        } else {
            scheduleWakeListen(500L)
        }
    }

    private fun submitPrompt(raw: String) {
        val prompt = raw.trim()
        if (prompt.isEmpty()) return
        inputField.setText("")
        hideKeyboardAndReleaseFocus()

        if (killSwitchRegex.containsMatchIn(prompt)) {
            triggerKillSwitch()
            return
        }

        if (agentJob?.isActive == true) {
            steeringQueue.add(prompt)
            statusLabel.text = "Steering: $prompt"
            speak("Got it, adjusting.")
            return
        }

        startAgentLoop(prompt)
    }

    private fun startAgentLoop(goal: String) {
        val apiKey = AgentPrefs.getApiKey(this)
        if (apiKey.isBlank()) {
            statusLabel.text = "Set your Gemini API key in SkyPilot app first"
            speak("Please set your Gemini API key in SkyPilot first.")
            return
        }
        val acc = AgentBus.accessibilityService
        if (acc == null) {
            statusLabel.text = "Enable SkyPilot Accessibility Service first"
            speak("Please enable SkyPilot Accessibility Service first.")
            return
        }

        wakeRestartJob?.cancel()
        steeringQueue.clear()
        annotationView.clearAll()
        stopBtn.visibility = View.VISIBLE
        statusLabel.text = "Starting: $goal"

        val client = GeminiAgentClient(apiKey, AgentPrefs.getModel(this))
        val speed = AgentPrefs.getSpeed(this)
        val mode = AgentPrefs.getMode(this)

        agentJob = scope.launch {
            val history = mutableListOf<String>()
            try {
                for (step in 1..20) {
                    statusLabel.text = "Step $step: Looking at screen..."
                    val screenshot = acc.captureScreenJpeg()
                    val uiTree = acc.dumpInteractiveUiTree()

                    val turn = client.nextStep(
                        goal = goal,
                        steeringNotes = steeringQueue.toList(),
                        history = history,
                        uiTreeSummary = uiTree,
                        screenshotJpeg = screenshot,
                        mode = mode
                    )
                    statusLabel.text = turn.statusText

                    for (action in turn.actions) {
                        if (action.sensitive && mode == AgentMode.ACT_AND_GUIDE) {
                            val promptMsg = "Confirm ${action.type}: ${action.text.ifBlank { "sensitive action" }}?"
                            speak("Should I proceed with ${action.type}?")
                            val approved = requestUserConfirmation(promptMsg)
                            if (!approved) {
                                statusLabel.text = "Cancelled by user"
                                speak("Cancelled.")
                                return@launch
                            }
                        }
                        executeAction(acc, action, speed, mode)
                        history.add("step $step: ${action.type}(${action.x},${action.y}) ${action.text}")
                        delay(speed.stepDelayMs)
                    }

                    if (turn.done) {
                        statusLabel.text = "Done: ${turn.statusText}"
                        speak(turn.statusText.ifBlank { "All done!" })
                        break
                    }
                }
            } catch (t: Throwable) {
                statusLabel.text = "Stopped: ${t.message?.take(80) ?: "error"}"
                speak("I ran into an error and stopped.")
            } finally {
                stopBtn.visibility = View.GONE
                confirmRow.visibility = View.GONE
                if (wakeModeEnabled) scheduleWakeListen(1200L)
            }
        }
    }

    private suspend fun executeAction(
        acc: SkyPilotAccessibilityService,
        action: AgentAction,
        speed: AgentSpeed,
        mode: AgentMode
    ) {
        val xNorm = action.x / 1000f
        val yNorm = action.y / 1000f

        when (action.type) {
            "annotate_circle" -> {
                annotationView.addAnnotation(
                    OverlayAnnotation("circle", xNorm, yNorm, radiusPx = action.radius.toFloat(), label = action.text)
                )
            }
            "annotate_arrow" -> {
                annotationView.addAnnotation(
                    OverlayAnnotation("arrow", xNorm, yNorm, action.x2 / 1000f, action.y2 / 1000f, label = action.text)
                )
            }
            "annotate_text" -> {
                annotationView.addAnnotation(
                    OverlayAnnotation("text", xNorm, yNorm, label = action.text)
                )
            }
            "wait" -> delay(action.durationMs)
            else -> {
                if (mode == AgentMode.GUIDE_ONLY) return
                when (action.type) {
                    "tap" -> {
                        annotationView.addAnnotation(OverlayAnnotation("tap_ripple", xNorm, yNorm, ttlMs = 700L))
                        acc.performTap(action.x, action.y)
                    }
                    "double_tap" -> {
                        annotationView.addAnnotation(OverlayAnnotation("tap_ripple", xNorm, yNorm, ttlMs = 700L))
                        acc.performTap(action.x, action.y)
                        delay(90L)
                        acc.performTap(action.x, action.y)
                    }
                    "long_press" -> {
                        annotationView.addAnnotation(OverlayAnnotation("tap_ripple", xNorm, yNorm, ttlMs = 900L))
                        acc.performTap(action.x, action.y, durationMs = 650L)
                    }
                    "swipe" -> acc.performSwipe(action.x, action.y, action.x2, action.y2, speed.swipeDurationMs)
                    "type_text" -> acc.performTypeText(action.text)
                    "back" -> acc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "home" -> acc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    "recents" -> acc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                    "open_app" -> acc.openAppByName(action.appName)
                }
            }
        }
    }

    private suspend fun requestUserConfirmation(prompt: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirm = deferred
        confirmPrompt.text = prompt
        confirmRow.visibility = View.VISIBLE
        return try {
            deferred.await()
        } finally {
            confirmRow.visibility = View.GONE
            pendingConfirm = null
        }
    }

    private fun resolveConfirmation(allowed: Boolean) {
        pendingConfirm?.complete(allowed)
    }

    private fun stopCurrentTask() {
        if (isListening) {
            speechRecognizer?.stopListening()
            isListening = false
            micBtn.text = "🎤"
        }
        pendingConfirm?.complete(false)
        agentJob?.cancel()
        agentJob = null
        annotationView.clearAll()
        stopBtn.visibility = View.GONE
        confirmRow.visibility = View.GONE
        statusLabel.text = "Stopped — ready for next command"
    }
}
