package com.geminiworkspace.pioverlay.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.geminiworkspace.pioverlay.data.ActivityStreamClient
import com.geminiworkspace.pioverlay.data.ConfigStore
import com.geminiworkspace.pioverlay.data.PiOverlayConfig
import com.geminiworkspace.pioverlay.service.GeminiFocusAccessibilityService
import com.geminiworkspace.pioverlay.service.PiOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var tester: ActivityStreamClient

    private lateinit var overlayStatusView: TextView
    private lateinit var a11yStatusView: TextView
    private lateinit var serverUrlInput: EditText
    private lateinit var readTokenInput: EditText
    private lateinit var onlyOverGeminiCheck: CheckBox
    private lateinit var includeGoogleAppCheck: CheckBox
    private lateinit var statusBanner: TextView
    private lateinit var toggleServiceBtn: Button

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configStore = ConfigStore(this)
        tester = ActivityStreamClient(uiScope)

        val cfg = configStore.load()
        val p = OverlayPalette.forContext(this)
        val helper = OverlayViewBuilder(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        root.addView(TextView(this).apply {
            text = "Gemini Pi Overlay"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(p.text)
        })

        root.addView(TextView(this).apply {
            text = "Pseudo-overlay showing live Gemini Workspace MCP & subagent traces over the Gemini app."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(p.muted)
            setPadding(0, dp(4), 0, dp(16))
        })

        // Permissions section
        overlayStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(overlayStatusView)

        root.addView(Button(this).apply {
            text = "1. Grant Overlay Permission"
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        })

        a11yStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(a11yStatusView)

        root.addView(Button(this).apply {
            text = "2. Enable Gemini Foreground Detector (Optional)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })

        // Server config
        root.addView(TextView(this).apply {
            text = "Server URL"
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(18), 0, dp(4))
        })

        serverUrlInput = EditText(this).apply {
            setText(cfg.serverUrl)
            hint = PiOverlayConfig.DEFAULT_SERVER_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        root.addView(serverUrlInput)

        root.addView(TextView(this).apply {
            text = "Read-Only Activity Token (activityReadToken)"
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(12), 0, dp(4))
        })

        readTokenInput = EditText(this).apply {
            setText(cfg.readToken)
            hint = "Bearer token from auth.json"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        root.addView(readTokenInput)

        onlyOverGeminiCheck = CheckBox(this).apply {
            text = "Show only when Gemini APK is in foreground"
            isChecked = cfg.onlyOverGemini
        }
        root.addView(onlyOverGeminiCheck)

        includeGoogleAppCheck = CheckBox(this).apply {
            text = "Also match Google app (com.google.android.googlequicksearchbox)"
            isChecked = cfg.includeGoogleApp
        }
        root.addView(includeGoogleAppCheck)

        statusBanner = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = helper.roundedBg(p.tonal, p.border, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
            text = "Ready"
        }
        root.addView(statusBanner)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnRow.addView(Button(this).apply {
            text = "Save & Test"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val next = readFormConfig()
                configStore.save(next)
                if (next.readToken.isBlank()) {
                    statusBanner.text = "Please enter activityReadToken first."
                    return@setOnClickListener
                }
                statusBanner.text = "Testing ${next.normalizedServerUrl}…"
                uiScope.launch {
                    val result = tester.testConnection(next)
                    statusBanner.text = result.fold(
                        onSuccess = { snap ->
                            "Connected · ${snap.activeSessions} active session(s), ${snap.calls.size} recent call(s)"
                        },
                        onFailure = { err ->
                            "Connection failed: ${err.message}"
                        },
                    )
                }
            }
        })

        toggleServiceBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (PiOverlayService.isRunning.value) {
                    PiOverlayService.stop(this@MainActivity)
                    statusBanner.text = "Overlay stopped."
                } else {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        statusBanner.text = "Grant Overlay Permission first."
                        return@setOnClickListener
                    }
                    configStore.save(readFormConfig())
                    requestNotificationPermissionIfNeeded()
                    PiOverlayService.start(this@MainActivity)
                    statusBanner.text = "Overlay service started. Open Gemini to see it."
                }
                refreshStatus()
            }
        }
        btnRow.addView(toggleServiceBtn)
        root.addView(btnRow)

        setContentView(ScrollView(this).apply { addView(root) })

        uiScope.launch {
            PiOverlayService.isRunning.collect { refreshStatus() }
        }
        uiScope.launch {
            GeminiFocusAccessibilityService.isServiceConnected.collect { refreshStatus() }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun readFormConfig(): PiOverlayConfig = PiOverlayConfig(
        serverUrl = serverUrlInput.text.toString(),
        readToken = readTokenInput.text.toString().trim(),
        onlyOverGemini = onlyOverGeminiCheck.isChecked,
        includeGoogleApp = includeGoogleAppCheck.isChecked,
    )

    private fun refreshStatus() {
        val canDraw = Settings.canDrawOverlays(this)
        overlayStatusView.text = if (canDraw) {
            "Overlay permission: Granted"
        } else {
            "Overlay permission: Required"
        }

        val a11yOn = GeminiFocusAccessibilityService.isServiceConnected.value
        a11yStatusView.text = if (a11yOn) {
            "Gemini foreground detector: Active (shows only over Gemini)"
        } else {
            "Gemini foreground detector: Off (overlay stays visible everywhere when started)"
        }

        toggleServiceBtn.text = if (PiOverlayService.isRunning.value) "Stop Overlay" else "Start Overlay"
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }
}
