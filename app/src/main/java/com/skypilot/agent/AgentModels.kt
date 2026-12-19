package com.skypilot.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

enum class AgentSpeed(val label: String, val stepDelayMs: Long, val swipeDurationMs: Long) {
    DELIBERATE("Deliberate", 1500L, 480L),
    BALANCED("Balanced", 950L, 300L),
    FAST("Fast", 450L, 180L)
}

enum class AgentMode(val label: String) {
    ACT_AND_GUIDE("Act + Guide"),
    GUIDE_ONLY("Guide Only (Annotate)")
}

data class AgentAction(
    val type: String,
    val x: Int = 500,
    val y: Int = 500,
    val x2: Int = 500,
    val y2: Int = 500,
    val radius: Int = 65,
    val text: String = "",
    val appName: String = "",
    val durationMs: Long = 500L,
    val sensitive: Boolean = false
)

data class AgentTurnResponse(
    val thought: String,
    val statusText: String,
    val actions: List<AgentAction>,
    val done: Boolean
)

data class OverlayAnnotation(
    val kind: String, // "circle", "arrow", "text", "tap_ripple"
    val xNorm: Float, // 0f..1f
    val yNorm: Float,
    val x2Norm: Float = 0f,
    val y2Norm: Float = 0f,
    val radiusPx: Float = 72f,
    val label: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val ttlMs: Long = 3500L
)

object AgentPrefs {
    private const val PREF_NAME = "skypilot_prefs"
    private const val KEY_API = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_SPEED = "agent_speed"
    private const val KEY_MODE = "agent_mode"

    fun getApiKey(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_API, "") ?: ""

    fun setApiKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_API, key.trim()).apply()
    }

    fun getModel(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODEL, "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"

    fun setModel(ctx: Context, model: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODEL, model.trim()).apply()
    }

    fun getSpeed(ctx: Context): AgentSpeed {
        val raw = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SPEED, AgentSpeed.BALANCED.name)
        return runCatching { AgentSpeed.valueOf(raw ?: "") }.getOrDefault(AgentSpeed.BALANCED)
    }

    fun setSpeed(ctx: Context, speed: AgentSpeed) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_SPEED, speed.name).apply()
    }

    fun getMode(ctx: Context): AgentMode {
        val raw = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODE, AgentMode.ACT_AND_GUIDE.name)
        return runCatching { AgentMode.valueOf(raw ?: "") }.getOrDefault(AgentMode.ACT_AND_GUIDE)
    }

    fun setMode(ctx: Context, mode: AgentMode) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
    }
}

object AgentBus {
    val isAccessibilityConnected = MutableStateFlow(false)
    val isHudRunning = MutableStateFlow(false)
    @Volatile
    var accessibilityService: SkyPilotAccessibilityService? = null
}
