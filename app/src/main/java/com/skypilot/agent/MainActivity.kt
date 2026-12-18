package com.skypilot.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var accStatus: TextView
    private lateinit var overlayStatus: TextView
    private lateinit var micStatus: TextView
    private lateinit var speedBtn: Button
    private lateinit var modeBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun buildUi(): ScrollView {
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dp(), 36.dp(), 20.dp(), 32.dp())
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        val title = TextView(this).apply {
            text = "SkyPilot for Android"
            textSize = 26f
            setTextColor(Color.WHITE)
            paint.isFakeBoldText = true
        }
        val subtitle = TextView(this).apply {
            text = "Voice & text screen-control assistant with live visual annotations — inspired by Skydive."
            textSize = 14f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 6.dp(), 0, 20.dp())
        }
        root.addView(title)
        root.addView(subtitle)

        // API Key Card
        val keyInput = EditText(this).apply {
            hint = "Paste Gemini API Key (AIza...)"
            setText(AgentPrefs.getApiKey(this@MainActivity))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 12f * dp
            }
        }
        val saveKeyBtn = Button(this).apply {
            text = "Save API Key"
            setOnClickListener {
                AgentPrefs.setApiKey(this@MainActivity, keyInput.text.toString())
                Toast.makeText(this@MainActivity, "API key saved", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(makeCard("1. Gemini API Key", keyInput, saveKeyBtn))

        // Permissions Card
        accStatus = TextView(this).apply { setTextColor(Color.parseColor("#E2E8F0")); textSize = 13f }
        val accBtn = Button(this).apply {
            text = "Enable Accessibility Service"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        overlayStatus = TextView(this).apply { setTextColor(Color.parseColor("#E2E8F0")); textSize = 13f }
        val overlayBtn = Button(this).apply {
            text = "Allow Draw Over Other Apps"
            setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }
        }

        micStatus = TextView(this).apply { setTextColor(Color.parseColor("#E2E8F0")); textSize = 13f }
        val micBtn = Button(this).apply {
            text = "Allow Microphone & Notifications"
            setOnClickListener {
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.toTypedArray()
                ActivityCompat.requestPermissions(this@MainActivity, perms, 201)
            }
        }
        root.addView(makeCard("2. Required Permissions", accStatus, accBtn, overlayStatus, overlayBtn, micStatus, micBtn))

        // Behavior Card
        speedBtn = Button(this).apply {
            setOnClickListener {
                val values = AgentSpeed.entries
                val next = values[(AgentPrefs.getSpeed(this@MainActivity).ordinal + 1) % values.size]
                AgentPrefs.setSpeed(this@MainActivity, next)
                refreshStatuses()
            }
        }
        modeBtn = Button(this).apply {
            setOnClickListener {
                val next = if (AgentPrefs.getMode(this@MainActivity) == AgentMode.ACT_AND_GUIDE) {
                    AgentMode.GUIDE_ONLY
                } else {
                    AgentMode.ACT_AND_GUIDE
                }
                AgentPrefs.setMode(this@MainActivity, next)
                refreshStatuses()
            }
        }
        root.addView(makeCard("3. Speed & Control Mode", speedBtn, modeBtn))

        // Launch HUD button
        val launchBtn = Button(this).apply {
            text = "Launch Floating SkyPilot Bar"
            textSize = 16f
            setTextColor(Color.parseColor("#0B1120"))
            setBackgroundColor(Color.parseColor("#38BDF8"))
            setPadding(16.dp(), 14.dp(), 16.dp(), 14.dp())
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Allow 'Draw Over Other Apps' first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val intent = Intent(this@MainActivity, FloatingHudService::class.java)
                ContextCompat.startForegroundService(this@MainActivity, intent)
                Toast.makeText(this@MainActivity, "SkyPilot HUD launched!", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(launchBtn)

        return ScrollView(this).apply { addView(root) }
    }

    private fun makeCard(heading: String, vararg children: View): LinearLayout {
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 14.dp(), 16.dp(), 14.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111827"))
                cornerRadius = 16f * dp
                setStroke(1, Color.parseColor("#1F2937"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16.dp() }

            addView(TextView(this@MainActivity).apply {
                text = heading
                textSize = 15f
                setTextColor(Color.parseColor("#38BDF8"))
                paint.isFakeBoldText = true
                setPadding(0, 0, 0, 8.dp())
            })
            children.forEach { addView(it) }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (AgentBus.isAccessibilityConnected.value) return true
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("$packageName/.SkyPilotAccessibilityService") ||
            enabled.contains("$packageName/com.skypilot.agent.SkyPilotAccessibilityService")
    }

    private fun refreshStatuses() {
        val accOk = isAccessibilityServiceEnabled()
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        accStatus.text = "Accessibility Service: " + if (accOk) "Connected" else "Not enabled"
        overlayStatus.text = "Draw Over Apps: " + if (overlayOk) "Allowed" else "Not allowed"
        micStatus.text = "Microphone: " + if (micOk) "Allowed" else "Optional (for voice)"

        speedBtn.text = "Action Speed: ${AgentPrefs.getSpeed(this).label}"
        modeBtn.text = "Mode: ${AgentPrefs.getMode(this).label}"
    }
}
