package com.geminiworkspace.pioverlay.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import com.geminiworkspace.pioverlay.data.DeviceKeyAuth
import com.geminiworkspace.pioverlay.data.PiOverlayConfig
import com.geminiworkspace.pioverlay.service.GeminiFocusAccessibilityService
import com.geminiworkspace.pioverlay.service.PiOverlayService
import com.geminiworkspace.pioverlay.shizuku.ShizukuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var tester: ActivityStreamClient

    private lateinit var shizukuStatusView: TextView
    private lateinit var shizukuAuthBtn: Button
    private lateinit var shizukuEnableA11yBtn: Button
    private lateinit var a11yStatusView: TextView
    private lateinit var nodeProbeView: TextView
    private lateinit var overlayStatusView: TextView
    private lateinit var serverUrlInput: EditText
    private lateinit var readTokenInput: EditText
    private lateinit var onlyOverGeminiCheck: CheckBox
    private lateinit var includeGoogleAppCheck: CheckBox
    private lateinit var statusBanner: TextView
    private lateinit var toggleFallbackBtn: Button

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshStatus() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshStatus() }
    }
    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuHelper.REQUEST_CODE) {
            runOnUiThread {
                statusBanner.text = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    "Shizuku permission granted! Tap \"Auto-Enable Accessibility via Shizuku\"."
                } else {
                    "Shizuku permission denied."
                }
                refreshStatus()
            }
        }
    }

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
            text = "Gemini Trace"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(p.text)
        })

        root.addView(TextView(this).apply {
            text = "No-root, no-repack TYPE_ACCESSIBILITY_OVERLAY with Shizuku API, scroll anchor tracking & viewport clipping over Gemini APK."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(p.muted)
            setPadding(0, dp(4), 0, dp(14))
        })

        // Shizuku section
        shizukuStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(shizukuStatusView)

        val shizukuRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        shizukuAuthBtn = Button(this).apply {
            text = "Request Shizuku"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                statusBanner.text = ShizukuHelper.requestPermission()
                refreshStatus()
            }
        }
        shizukuEnableA11yBtn = Button(this).apply {
            text = "Auto-Enable A11y"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                statusBanner.text = "Enabling Accessibility via Shizuku…"
                uiScope.launch {
                    val res = ShizukuHelper.enableAccessibilityViaShizuku(this@MainActivity)
                    statusBanner.text = res.fold(
                        onSuccess = { out ->
                            if (out.startsWith("OK")) {
                                "Shizuku enabled Accessibility! Open Gemini APK now."
                            } else {
                                "Shizuku result: $out"
                            }
                        },
                        onFailure = { err -> "Shizuku failed: ${err.message}" },
                    )
                    refreshStatus()
                }
            }
        }
        shizukuRow.addView(shizukuAuthBtn)
        shizukuRow.addView(shizukuEnableA11yBtn)
        root.addView(shizukuRow)

        // Accessibility manual fallback
        a11yStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(a11yStatusView)

        root.addView(Button(this).apply {
            text = "Open Accessibility Settings (Manual)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })

        // Live DOM / Node Probe readout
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

        // SSH-style Device Public Key Auth section
        val deviceIdentity = runCatching { DeviceKeyAuth.getOrCreateIdentity() }.getOrNull()
        root.addView(TextView(this).apply {
            text = "设备公钥认证 (推荐 · 类似 SSH)"
            setTextColor(p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(4))
        })

        val keyInfoView = TextView(this).apply {
            text = if (deviceIdentity != null) {
                "Key ID: ${deviceIdentity.keyId} (ECDSA P-256 · AndroidKeyStore)\n留空下方 Token 即自动使用本机公钥免密连接"
            } else {
                "Keystore 初始化失败，请回退使用下方 Token"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.muted)
            background = helper.roundedBg(p.codeBg, p.border, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        root.addView(keyInfoView)

        root.addView(Button(this).apply {
            text = "复制设备公钥 (PEM)"
            isEnabled = deviceIdentity != null
            setOnClickListener {
                val id = deviceIdentity ?: return@setOnClickListener
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Public Key", id.publicKeyPem))
                statusBanner.text = "已复制公钥 (Key ID: ${id.keyId})，添加到 ~/.gemini-workspace/authorized_devices.json 即可"
            }
        })

        root.addView(TextView(this).apply {
            text = "Read-Only Activity Token (可选 · 仅用于旧版兼容)"
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8), 0, dp(4))
        })

        readTokenInput = EditText(this).apply {
            setText(cfg.readToken)
            hint = "留空以使用设备公钥认证"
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
                val authLabel = if (next.readToken.isBlank()) "设备公钥" else "Bearer Token"
                statusBanner.text = "Testing ${next.normalizedServerUrl} ($authLabel)…"
                uiScope.launch {
                    val result = tester.testConnection(next)
                    statusBanner.text = result.fold(
                        onSuccess = { snap ->
                            "已连接 ($authLabel) · ${snap.activeSessions} 个活跃通道 · ${snap.calls.size} 条记录"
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

        // Register Shizuku listeners AFTER all views are initialized (sticky callback fires immediately!)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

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
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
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
        if (!::toggleFallbackBtn.isInitialized) return
        val shizuku = ShizukuHelper.currentStatus()
        shizukuStatusView.text = when {
            !shizuku.binderAlive -> "Shizuku: Not running (start Shizuku app first)"
            shizuku.preV11 -> "Shizuku: Unsupported (< v11)"
            shizuku.permissionGranted -> {
                val mode = if (shizuku.uid == 0) "Root (UID 0)" else "ADB (UID ${shizuku.uid ?: 2000})"
                "Shizuku: Authorized · $mode"
            }
            else -> "Shizuku: Running — tap Request Shizuku to authorize"
        }
        shizukuAuthBtn.isEnabled = shizuku.binderAlive && !shizuku.permissionGranted
        shizukuEnableA11yBtn.isEnabled = shizuku.binderAlive && shizuku.permissionGranted

        val a11yOn = GeminiFocusAccessibilityService.isServiceConnected.value
        a11yStatusView.text = if (a11yOn) {
            "Accessibility Overlay (TYPE_ACCESSIBILITY_OVERLAY): ACTIVE — open Gemini APK"
        } else {
            "Accessibility Overlay: OFF (use Auto-Enable A11y via Shizuku or open Settings)"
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
