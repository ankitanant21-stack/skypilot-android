package com.skypilot.agent

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiAgentClient(
    private val apiKey: String,
    private val model: String = "gemini-3.5-flash-lite"
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    suspend fun nextStep(
        goal: String,
        steeringNotes: List<String>,
        history: List<String>,
        uiTreeSummary: String,
        screenshotJpeg: ByteArray?,
        mode: AgentMode
    ): AgentTurnResponse = withContext(Dispatchers.IO) {
        val systemPrompt = buildSystemPrompt(mode)
        val userPrompt = buildString {
            appendLine("USER GOAL: $goal")
            if (steeringNotes.isNotEmpty()) {
                appendLine("LIVE STEERING UPDATES (highest priority):")
                steeringNotes.forEach { appendLine("- $it") }
            }
            if (history.isNotEmpty()) {
                appendLine("RECENT ACTIONS:")
                history.takeLast(8).forEach { appendLine("- $it") }
            }
            appendLine("VISIBLE INTERACTIVE UI ELEMENTS (coordinates normalized 0..1000):")
            appendLine(uiTreeSummary.take(4500))
        }

        val parts = JSONArray().apply {
            put(JSONObject().put("text", userPrompt))
            if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
                val b64 = Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP)
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", b64)
                    )
                )
            }
        }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json")
            )
        }

        val payloadStr = payload.toString()
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val fallbackModel = if (model == "gemini-3.6-flash") "gemini-3.5-flash-lite" else "gemini-3.6-flash"
        val attempts = listOf(model, model, fallbackModel, fallbackModel)
        var lastErr = "Unknown Gemini API error"

        for ((idx, candidateModel) in attempts.withIndex()) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent?key=$apiKey"
            val req = Request.Builder()
                .url(url)
                .post(payloadStr.toRequestBody(mediaType))
                .build()

            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    return@withContext parseResponse(body)
                }
                val cleanMsg = runCatching {
                    JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("").ifBlank { body.take(120) }
                lastErr = "API ${resp.code}:$cleanMsg"

                if (resp.code in listOf(429, 500, 502, 503, 504) && idx < attempts.lastIndex) {
                    delay(1500L * (idx + 1))
                } else if (resp.code == 404 && idx < attempts.lastIndex) {
                    delay(200L)
                } else {
                    throw IllegalStateException(lastErr)
                }
            }
        }
        throw IllegalStateException(lastErr)
    }

    private fun buildSystemPrompt(mode: AgentMode): String = """
        You are SkyPilot, a real-time Android screen-control and visual-guidance assistant.
        You receive a live screenshot of the user's Android screen plus a list of interactive UI elements.
        All screen coordinates MUST be normalized integers from 0 to 1000:
        - x=0 is left edge, x=1000 is right edge
        - y=0 is top edge, y=1000 is bottom edge

        CURRENT MODE: ${mode.name}${if (mode == AgentMode.GUIDE_ONLY) "GUIDE_ONLY is active: NEVER emit tap/swipe/type_text/open_app. ONLY emit annotate_circle, annotate_arrow, annotate_text, and set done=true once you have shown the user where to tap." else "ACT_AND_GUIDE is active: You may execute device actions and also draw helpful annotations."}

        Return ONLY valid JSON matching this schema:
        {
          "thought": "brief internal reasoning",
          "status_text": "short 3-7 word status shown in the floating HUD",
          "done": false,
          "actions": [
            {
              "type": "tap|double_tap|long_press|swipe|type_text|back|home|recents|open_app|annotate_circle|annotate_arrow|annotate_text|wait",
              "x": 500,
              "y": 500,
              "x2": 500,
              "y2": 200,
              "radius": 65,
              "text": "text to type or annotation label",
              "appName": "app name if type=open_app",
              "durationMs": 400,
              "sensitive": false
            }
          ]
        }

        Rules:
        1. Emit 1-2 atomic actions per turn so the loop stays responsive to user interruptions.
        2. Set "sensitive": true on any action that sends a message/email, makes a payment/purchase, deletes data, or submits a form.
        3. If the user asks "show me how" or "where is", use annotate_circle / annotate_arrow / annotate_text instead of tapping.
        4. When the goal is complete, set "done": true and explain briefly in "status_text".
    """.trimIndent()

    private fun parseResponse(rawJson: String): AgentTurnResponse {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw IllegalStateException("No candidates returned by Gemini")
        if (candidates.length() == 0) {
            throw IllegalStateException("Empty response from Gemini")
        }

        val firstContent = candidates.getJSONObject(0).optJSONObject("content")
            ?: throw IllegalStateException("Response blocked or missing content")
        val rawText = firstContent.getJSONArray("parts")
            .getJSONObject(0)
            .optString("text", "")
            .trim()

        val cleaned = rawText
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val obj = JSONObject(cleaned)
        val actionsJson = obj.optJSONArray("actions") ?: JSONArray()
        val actions = mutableListOf<AgentAction>()
        for (i in 0 until actionsJson.length()) {
            val a = actionsJson.getJSONObject(i)
            actions.add(
                AgentAction(
                    type = a.optString("type", "wait"),
                    x = a.optInt("x", 500).coerceIn(0, 1000),
                    y = a.optInt("y", 500).coerceIn(0, 1000),
                    x2 = a.optInt("x2", 500).coerceIn(0, 1000),
                    y2 = a.optInt("y2", 500).coerceIn(0, 1000),
                    radius = a.optInt("radius", 65).coerceIn(25, 220),
                    text = a.optString("text", ""),
                    appName = a.optString("appName", ""),
                    durationMs = a.optLong("durationMs", 400L).coerceIn(100L, 3000L),
                    sensitive = a.optBoolean("sensitive", false)
                )
            )
        }

        return AgentTurnResponse(
            thought = obj.optString("thought", ""),
            statusText = obj.optString("status_text", "Working..."),
            actions = actions,
            done = obj.optBoolean("done", false)
        )
    }
}
