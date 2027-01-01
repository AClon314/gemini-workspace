package com.geminiworkspace.pioverlay.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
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
import com.geminiworkspace.pioverlay.data.I18n
import com.geminiworkspace.pioverlay.data.PiOverlayConfig
import com.geminiworkspace.pioverlay.service.GeminiFocusAccessibilityService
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
    private lateinit var serverUrlInput: EditText
    private lateinit var onlyOverGeminiCheck: CheckBox
    private lateinit var includeGoogleAppCheck: CheckBox
    private lateinit var statusBanner: TextView
    private var selectedLanguage: String = "auto"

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
                    I18n.t("android.shizuku.granted")
                } else {
                    I18n.t("android.shizuku.denied")
                }
                refreshStatus()
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configStore = ConfigStore(this)
        val cfg = configStore.load()
        selectedLanguage = cfg.language
        I18n.init(this, selectedLanguage)
        tester = ActivityStreamClient(uiScope)

        val p = OverlayPalette.forContext(this)
        val helper = OverlayViewBuilder(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        root.addView(TextView(this).apply {
            text = I18n.t("app.name")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(p.text)
        })

        root.addView(TextView(this).apply {
            text = I18n.t("app.tagline")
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
            text = I18n.t("android.shizuku.request")
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                statusBanner.text = ShizukuHelper.requestPermission()
                refreshStatus()
            }
        }
        shizukuEnableA11yBtn = Button(this).apply {
            text = I18n.t("android.shizuku.auto_enable")
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                statusBanner.text = I18n.t("android.shizuku.enabling")
                uiScope.launch {
                    val res = ShizukuHelper.enableAccessibilityViaShizuku(this@MainActivity)
                    statusBanner.text = res.fold(
                        onSuccess = { out ->
                            if (out.startsWith("OK")) {
                                I18n.t("android.shizuku.enabled")
                            } else {
                                I18n.t("android.shizuku.result", "output" to out)
                            }
                        },
                        onFailure = { err -> I18n.t("android.shizuku.failed", "error" to (err.message ?: "")) },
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
            text = I18n.t("android.a11y.open_settings")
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
            text = I18n.t("auth.server.url_label")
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
            text = I18n.t("auth.device.section_title")
            setTextColor(p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(4))
        })

        root.addView(TextView(this).apply {
            text = if (deviceIdentity != null) {
                I18n.t("auth.device.key_info", "keyId" to deviceIdentity.keyId)
            } else {
                I18n.t("auth.device.keystore_error")
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.muted)
            background = helper.roundedBg(p.codeBg, p.border, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        })

        root.addView(Button(this).apply {
            text = I18n.t("common.action.copy_public_key")
            isEnabled = deviceIdentity != null
            setOnClickListener {
                val id = deviceIdentity ?: return@setOnClickListener
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Public Key", id.publicKeyPem))
                statusBanner.text = I18n.t("auth.device.copied", "keyId" to id.keyId)
            }
        })

        // Language selector row
        root.addView(TextView(this).apply {
            text = I18n.t("common.language.label")
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(10), 0, dp(4))
        })
        val langRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val langOptions = listOf(
            "auto" to I18n.t("common.language.auto"),
            "zh-CN" to I18n.t("common.language.zh_cn"),
            "en" to I18n.t("common.language.en"),
        )
        for ((code, label) in langOptions) {
            langRow.addView(Button(this).apply {
                text = if (selectedLanguage == code) "✓ $label" else label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    if (selectedLanguage == code) return@setOnClickListener
                    selectedLanguage = code
                    I18n.setLanguage(code)
                    configStore.save(readFormConfig())
                    GeminiFocusAccessibilityService.notifyConfigChanged()
                    recreate()
                }
            })
        }
        root.addView(langRow)

        onlyOverGeminiCheck = CheckBox(this).apply {
            text = I18n.t("android.option.only_over_gemini")
            isChecked = cfg.onlyOverGemini
        }
        root.addView(onlyOverGeminiCheck)

        includeGoogleAppCheck = CheckBox(this).apply {
            text = I18n.t("android.option.include_google_app")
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
            text = I18n.t("common.status.ready")
        }
        root.addView(statusBanner)

        root.addView(Button(this).apply {
            text = I18n.t("common.action.save_and_test")
            setOnClickListener {
                val next = readFormConfig()
                configStore.save(next)
                GeminiFocusAccessibilityService.notifyConfigChanged()
                val modeLabel = I18n.t("auth.mode.device_key")
                statusBanner.text = I18n.t("auth.test.testing", "url" to next.normalizedServerUrl, "mode" to modeLabel)
                uiScope.launch {
                    val result = tester.testConnection(next)
                    statusBanner.text = result.fold(
                        onSuccess = { snap ->
                            I18n.t(
                                "auth.test.connected",
                                "mode" to modeLabel,
                                "sessions" to snap.activeSessions,
                                "calls" to snap.calls.size,
                            )
                        },
                        onFailure = { err ->
                            I18n.t("auth.test.failed", "error" to (err.message ?: ""))
                        },
                    )
                }
            }
        })

        setContentView(ScrollView(this).apply { addView(root) })

        // Register Shizuku listeners AFTER all views are initialized
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        uiScope.launch {
            GeminiFocusAccessibilityService.isServiceConnected.collect { refreshStatus() }
        }
        uiScope.launch {
            GeminiFocusAccessibilityService.lastNodeDebug.collect { info ->
                nodeProbeView.text = I18n.t("android.dom_probe.prefix", "info" to info)
            }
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
        onlyOverGemini = onlyOverGeminiCheck.isChecked,
        includeGoogleApp = includeGoogleAppCheck.isChecked,
        language = selectedLanguage,
    )

    private fun refreshStatus() {
        if (!::shizukuAuthBtn.isInitialized) return
        val shizuku = ShizukuHelper.currentStatus()
        shizukuStatusView.text = when {
            !shizuku.binderAlive -> I18n.t("android.shizuku.not_running")
            shizuku.preV11 -> I18n.t("android.shizuku.unsupported")
            shizuku.permissionGranted -> {
                val mode = if (shizuku.uid == 0) "Root (UID 0)" else "ADB (UID ${shizuku.uid ?: 2000})"
                I18n.t("android.shizuku.authorized", "mode" to mode)
            }
            else -> I18n.t("android.shizuku.running")
        }
        shizukuAuthBtn.isEnabled = shizuku.binderAlive && !shizuku.permissionGranted
        shizukuEnableA11yBtn.isEnabled = shizuku.binderAlive && shizuku.permissionGranted

        val a11yOn = GeminiFocusAccessibilityService.isServiceConnected.value
        a11yStatusView.text = if (a11yOn) {
            I18n.t("android.a11y.active")
        } else {
            I18n.t("android.a11y.off")
        }
    }
}
