package com.geminiworkspace.pioverlay.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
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

    private lateinit var a11yStatusView: TextView
    private lateinit var nodeProbeView: TextView
    private lateinit var overlayStatusView: TextView
    private lateinit var serverUrlInput: EditText
    private lateinit var readTokenInput: EditText
    private lateinit var onlyOverGeminiCheck: CheckBox
    private lateinit var includeGoogleAppCheck: CheckBox
    private lateinit var statusBanner: TextView
    private lateinit var toggleFallbackBtn: Button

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
            text = "No-root, no-repack TYPE_ACCESSIBILITY_OVERLAY with scroll anchor tracking & viewport clipping over Gemini APK."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(p.muted)
            setPadding(0, dp(4), 0, dp(16))
        })

        // Primary recommended mode: Accessibility Overlay (no SYSTEM_ALERT_WINDOW needed)
        a11yStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(a11yStatusView)

        root.addView(Button(this).apply {
            text = "1. Open Accessibility Settings (Recommended)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })

        // Shizuku / ADB helper for Android 13+ restricted settings & auto-enable
        val componentName = "$packageName/${GeminiFocusAccessibilityService::class.java.name}"
        val adbScript = buildString {
            appendLine("appops set $packageName ACCESS_RESTRICTED_SETTINGS allow")
            appendLine("settings put secure enabled_accessibility_services $componentName")
            append("settings put secure accessibility_enabled 1")
        }

        root.addView(Button(this).apply {
            text = "Copy Shizuku / ADB Auto-Enable Commands"
            setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("shizuku_enable", adbScript))
                statusBanner.text = "Copied Shizuku/ADB commands (unlocks Android 13+ restricted settings & enables Accessibility)."
            }
        })

        // Live DOM / Node Probe readout (Step 1 verification)
        nodeProbeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.muted)
            background = helper.roundedBg(p.codeBg, p.border, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(12)
            }
        }
        root.addView(nodeProbeView)

        // Server config
        root.addView(TextView(this).apply {
            text = "Server URL"
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(4))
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
            setPadding(0, dp(10), 0, dp(4))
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
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
            text = "Ready"
        }
        root.addView(statusBanner)

        root.addView(Button(this).apply {
            text = "Save, Apply & Test Connection"
            setOnClickListener {
                val next = readFormConfig()
                configStore.save(next)
                GeminiFocusAccessibilityService.notifyConfigChanged()
                if (next.readToken.isBlank()) {
                    statusBanner.text = "Saved. Enter activityReadToken to connect."
                    return@setOnClickListener
                }
                statusBanner.text = "Testing ${next.normalizedServerUrl}…"
                uiScope.launch {
                    val result = tester.testConnection(next)
                    statusBanner.text = result.fold(
                        onSuccess = { snap ->
                            "Connected · ${snap.activeSessions} live session(s), ${snap.calls.size} recent call(s)"
                        },
                        onFailure = { err ->
                            "Connection failed: ${err.message}"
                        },
                    )
                }
            }
        })

        // Fallback mode: standalone SYSTEM_ALERT_WINDOW without Accessibility
        overlayStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(p.muted)
            setPadding(0, dp(16), 0, dp(6))
        }
        root.addView(overlayStatusView)

        val fallbackRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fallbackRow.addView(Button(this).apply {
            text = "Grant Overlay"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        })

        toggleFallbackBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (PiOverlayService.isRunning.value) {
                    PiOverlayService.stop(this@MainActivity)
                    statusBanner.text = "Fallback overlay stopped."
                } else {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        statusBanner.text = "Grant Overlay permission first for fallback mode."
                        return@setOnClickListener
                    }
                    configStore.save(readFormConfig())
                    requestNotificationPermissionIfNeeded()
                    PiOverlayService.start(this@MainActivity)
                    statusBanner.text = "Fallback always-on overlay started."
                }
                refreshStatus()
            }
        }
        fallbackRow.addView(toggleFallbackBtn)
        root.addView(fallbackRow)

        setContentView(ScrollView(this).apply { addView(root) })

        uiScope.launch {
            GeminiFocusAccessibilityService.isServiceConnected.collect { refreshStatus() }
        }
        uiScope.launch {
            GeminiFocusAccessibilityService.lastNodeDebug.collect { info ->
                nodeProbeView.text = "DOM Probe: $info"
            }
        }
        uiScope.launch {
            PiOverlayService.isRunning.collect { refreshStatus() }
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
        val a11yOn = GeminiFocusAccessibilityService.isServiceConnected.value
        a11yStatusView.text = if (a11yOn) {
            "Accessibility Overlay (TYPE_ACCESSIBILITY_OVERLAY): ACTIVE — open Gemini APK"
        } else {
            "Accessibility Overlay: OFF (recommended — no SYSTEM_ALERT_WINDOW needed)"
        }

        val canDraw = Settings.canDrawOverlays(this)
        overlayStatusView.text = "Fallback mode (no Accessibility): Overlay permission ${if (canDraw) "Granted" else "Not granted"}"
        toggleFallbackBtn.text = if (PiOverlayService.isRunning.value) "Stop Fallback" else "Start Fallback"
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }
}
