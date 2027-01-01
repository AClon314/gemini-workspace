package com.geminispace.geminitrace.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.geminispace.geminitrace.BuildConfig
import com.geminispace.geminitrace.data.ActivityStreamClient
import com.geminispace.geminitrace.data.ConfigStore
import com.geminispace.geminitrace.data.DeviceKeyAuth
import com.geminispace.geminitrace.data.I18n
import com.geminispace.geminitrace.data.GeminiTraceConfig
import com.geminispace.geminitrace.service.GeminiFocusAccessibilityService
import com.geminispace.geminitrace.shizuku.ShizukuHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var tester: ActivityStreamClient

    private lateinit var oneClickContainer: LinearLayout
    private lateinit var advancedContainer: LinearLayout
    private lateinit var serverUrlSimpleInput: EditText
    private lateinit var startBigBtn: Button
    private lateinit var logSection: LinearLayout
    private lateinit var logTextView: TextView

    private lateinit var shizukuStatusView: TextView
    private lateinit var shizukuAuthBtn: Button
    private lateinit var shizukuEnableA11yBtn: Button
    private lateinit var a11yStatusView: TextView
    private lateinit var nodeProbeView: TextView
    private lateinit var serverUrlAdvInput: EditText
    private lateinit var onlyOverGeminiCheck: CheckBox
    private lateinit var liveRefreshInput: EditText
    private lateinit var statusBanner: TextView

    private var selectedLanguage: String = "auto"
    private var advancedMode: Boolean = false
    private var pendingShizukuPermission: CompletableDeferred<Boolean>? = null
    private val logLines = mutableListOf<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshStatus() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshStatus() }
    }
    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuHelper.REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            pendingShizukuPermission?.complete(granted)
            pendingShizukuPermission = null
            runOnUiThread {
                val msg = if (granted) {
                    I18n.t("android.shizuku.granted")
                } else {
                    I18n.t("android.shizuku.denied")
                }
                statusBanner.text = msg
                appendLog(msg)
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
        advancedMode = savedInstanceState?.getBoolean(STATE_ADVANCED_MODE, false) ?: false
        I18n.init(this, selectedLanguage)
        tester = ActivityStreamClient(uiScope)

        val p = OverlayPalette.forContext(this)
        val helper = OverlayViewBuilder(this)

        @Suppress("DEPRECATION")
        window.statusBarColor = p.surface
        @Suppress("DEPRECATION")
        window.navigationBarColor = p.surface
        val decor = window.decorView
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val appearance = if (p.isDark) 0 else {
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            }
            decor.post {
                runCatching {
                    window.insetsController?.setSystemBarsAppearance(
                        appearance,
                        android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    )
                }
            }
        } else if (!p.isDark) {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.surface)
            setPadding(dp(20), dp(24), dp(20), dp(28))
        }

        // Top header bar: Title + compact Language dropdown Spinner
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(this).apply {
            text = I18n.t("app.name")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.text)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val langCodes = listOf("auto", "zh-CN", "en")
        val langLabels = listOf(
            I18n.t("common.language.auto"),
            I18n.t("common.language.zh_cn"),
            I18n.t("common.language.en"),
        )
        val langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, langLabels)
            val initIdx = langCodes.indexOf(selectedLanguage).coerceAtLeast(0)
            setSelection(initIdx, false)
            minimumHeight = dp(48)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val code = langCodes.getOrNull(position) ?: "auto"
                    if (code == selectedLanguage) return
                    selectedLanguage = code
                    I18n.setLanguage(code)
                    configStore.save(readCurrentConfig())
                    GeminiFocusAccessibilityService.notifyConfigChanged()
                    recreate()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        headerRow.addView(langSpinner)
        root.addView(headerRow)

        root.addView(TextView(this).apply {
            text = I18n.t("app.tagline")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(p.muted)
            setPadding(0, dp(4), 0, dp(16))
        })

        // ============================================================
        // 1. One-Click Mode (Default)
        // ============================================================
        oneClickContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        oneClickContainer.addView(TextView(this).apply {
            text = I18n.t("auth.server.url_label")
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, dp(4))
        })

        serverUrlSimpleInput = EditText(this).apply {
            setText(cfg.serverUrl)
            hint = GeminiTraceConfig.DEFAULT_SERVER_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            minHeight = dp(48)
        }
        oneClickContainer.addView(serverUrlSimpleInput)

        // Prominent large Start button (Material 3 rounded pill, 58dp height)
        startBigBtn = Button(this).apply {
            text = I18n.t("android.action.start")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#0B57D0"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(58),
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(10)
            }
            setOnClickListener { runOneClickStart() }
        }
        oneClickContainer.addView(startBigBtn)

        // Switch to Advanced Mode button
        oneClickContainer.addView(Button(this).apply {
            text = I18n.t("android.mode.advanced")
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener {
                serverUrlAdvInput.setText(serverUrlSimpleInput.text.toString())
                setMode(advanced = true)
            }
        })

        // Read-only selectable Log Area (revealed & appended when Start is tapped)
        logSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(16)
            }
        }

        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(TextView(this).apply {
            text = I18n.t("android.log.title")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.text)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        logHeader.addView(Button(this).apply {
            text = I18n.t("android.log.copy_all")
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Log", logLines.joinToString("\n")))
                appendLog(I18n.t("android.log.copied"))
            }
        })
        logSection.addView(logHeader)

        logTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.text)
            setTextIsSelectable(true)
            background = helper.roundedBg(p.codeBg, p.border, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
            }
        }
        logSection.addView(logTextView)

        logSection.addView(TextView(this).apply {
            text = I18n.t("android.log.hint")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(p.muted)
            setPadding(dp(4), dp(6), 0, 0)
        })

        oneClickContainer.addView(logSection)
        root.addView(oneClickContainer)

        // ============================================================
        // 2. Advanced Mode (Full Authorization & Diagnostics)
        // ============================================================
        advancedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        advancedContainer.addView(Button(this).apply {
            text = "← ${I18n.t("android.mode.back_to_one_click")}"
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener {
                serverUrlSimpleInput.setText(serverUrlAdvInput.text.toString())
                setMode(advanced = false)
            }
        })

        shizukuStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(6))
        }
        advancedContainer.addView(shizukuStatusView)

        val shizukuRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        shizukuAuthBtn = Button(this).apply {
            text = I18n.t("android.shizuku.request")
            minHeight = dp(48)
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
            minHeight = dp(48)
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
        advancedContainer.addView(shizukuRow)

        a11yStatusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(12), 0, dp(6))
        }
        advancedContainer.addView(a11yStatusView)

        advancedContainer.addView(Button(this).apply {
            text = I18n.t("android.a11y.open_settings")
            minHeight = dp(48)
            setOnClickListener {
                openAccessibilitySettingsHighlightingSelf()
            }
        })

        nodeProbeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.muted)
            setTextIsSelectable(true)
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
        advancedContainer.addView(nodeProbeView)

        advancedContainer.addView(TextView(this).apply {
            text = I18n.t("auth.server.url_label")
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(4))
        })

        serverUrlAdvInput = EditText(this).apply {
            setText(cfg.serverUrl)
            hint = GeminiTraceConfig.DEFAULT_SERVER_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            minHeight = dp(48)
        }
        advancedContainer.addView(serverUrlAdvInput)

        val deviceIdentity = runCatching { DeviceKeyAuth.getOrCreateIdentity() }.getOrNull()
        advancedContainer.addView(TextView(this).apply {
            text = I18n.t("auth.device.section_title")
            setTextColor(p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(4))
        })

        advancedContainer.addView(TextView(this).apply {
            text = if (deviceIdentity != null) {
                I18n.t("auth.device.key_info", "keyId" to deviceIdentity.keyId)
            } else {
                I18n.t("auth.device.keystore_error")
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(p.muted)
            setTextIsSelectable(true)
            background = helper.roundedBg(p.codeBg, p.border, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        })

        advancedContainer.addView(Button(this).apply {
            text = I18n.t("common.action.copy_public_key")
            minHeight = dp(48)
            isEnabled = deviceIdentity != null
            setOnClickListener {
                val id = deviceIdentity ?: return@setOnClickListener
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Public Key", id.publicKeyPem))
                statusBanner.text = I18n.t("auth.device.copied", "keyId" to id.keyId)
            }
        })

        onlyOverGeminiCheck = CheckBox(this).apply {
            text = I18n.t("android.option.only_over_gemini")
            isChecked = cfg.onlyOverGemini
        }
        advancedContainer.addView(onlyOverGeminiCheck)

        advancedContainer.addView(TextView(this).apply {
            text = I18n.t("android.option.live_refresh_interval")
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8), 0, dp(4))
        })

        liveRefreshInput = EditText(this).apply {
            setText(cfg.clampedLiveRefreshIntervalMs.toString())
            hint = GeminiTraceConfig.DEFAULT_LIVE_REFRESH_MS.toString()
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            minHeight = dp(48)
        }
        advancedContainer.addView(liveRefreshInput)

        statusBanner = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setTextIsSelectable(true)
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
        advancedContainer.addView(statusBanner)

        advancedContainer.addView(Button(this).apply {
            text = I18n.t("common.action.save_and_test")
            minHeight = dp(48)
            setOnClickListener {
                val next = readCurrentConfig()
                liveRefreshInput.setText(next.clampedLiveRefreshIntervalMs.toString())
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

        root.addView(advancedContainer)

        // ============================================================
        // 3. About & Open Source Acknowledgements
        // ============================================================
        val aboutCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = helper.roundedBg(p.tonal, p.border, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(20)
                bottomMargin = dp(8)
            }
        }
        aboutCard.addView(TextView(this).apply {
            text = "关于 Gemini Trace v${BuildConfig.VERSION_NAME} (MIT)"
            setTextColor(p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        aboutCard.addView(TextView(this).apply {
            text = "项目主页：https://github.com/AClon314/gemini-workspace ↗"
            setTextColor(p.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/AClon314/gemini-workspace"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        })
        aboutCard.addView(TextView(this).apply {
            text = "开源引用鸣谢：Shizuku API (RikkaApps, Apache-2.0) · Kotlin Coroutines (JetBrains, Apache-2.0) · AndroidX Core KTX (Google, Apache-2.0) · devspace & agy-fast (MIT)"
            setTextColor(p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        root.addView(aboutCard)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.surface)
            isFillViewport = true
            addView(root)
        })

        setMode(advanced = advancedMode)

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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ADVANCED_MODE, advancedMode)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        pendingShizukuPermission?.cancel()
        pendingShizukuPermission = null
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setMode(advanced: Boolean) {
        advancedMode = advanced
        oneClickContainer.visibility = if (advanced) View.GONE else View.VISIBLE
        advancedContainer.visibility = if (advanced) View.VISIBLE else View.GONE
    }

    private fun appendLog(line: String) {
        val ts = timeFmt.format(Date())
        logLines.add("[$ts] $line")
        logSection.visibility = View.VISIBLE
        logTextView.text = logLines.joinToString("\n")
    }

    private fun runOneClickStart() {
        startBigBtn.isEnabled = false
        startBigBtn.text = I18n.t("android.action.starting")
        val cfg = readCurrentConfig()
        serverUrlAdvInput.setText(cfg.normalizedServerUrl)
        configStore.save(cfg)

        appendLog("${I18n.t("auth.server.url_label")}: ${cfg.normalizedServerUrl}")
        val identity = runCatching { DeviceKeyAuth.getOrCreateIdentity() }.getOrNull()
        if (identity != null) {
            appendLog("Key ID: ${identity.keyId} (ECDSA P-256)")
        } else {
            appendLog(I18n.t("auth.device.keystore_error"))
        }

        uiScope.launch {
            try {
                // 1. Ensure Accessibility overlay is active (auto-enable via Shizuku if needed)
                var a11yReady = GeminiFocusAccessibilityService.isServiceConnected.value
                if (a11yReady) {
                    appendLog(I18n.t("android.a11y.active"))
                } else {
                    var shizuku = ShizukuHelper.currentStatus()
                    if (shizuku.binderAlive && !shizuku.preV11 && !shizuku.permissionGranted) {
                        appendLog(I18n.t("android.shizuku.request"))
                        val deferred = CompletableDeferred<Boolean>()
                        pendingShizukuPermission?.cancel()
                        pendingShizukuPermission = deferred
                        val requested = runCatching {
                            Shizuku.requestPermission(ShizukuHelper.REQUEST_CODE)
                            true
                        }.getOrDefault(false)
                        if (requested) {
                            val granted = withTimeoutOrNull(60_000L) { deferred.await() } ?: false
                            if (pendingShizukuPermission === deferred) {
                                pendingShizukuPermission = null
                            }
                            if (!granted) {
                                Toast.makeText(
                                    this@MainActivity,
                                    I18n.t("android.shizuku.denied"),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                return@launch
                            }
                            shizuku = ShizukuHelper.currentStatus()
                        } else {
                            if (pendingShizukuPermission === deferred) {
                                pendingShizukuPermission = null
                            }
                        }
                    }

                    if (shizuku.binderAlive && shizuku.permissionGranted) {
                        appendLog(I18n.t("android.shizuku.enabling"))
                        val res = ShizukuHelper.enableAccessibilityViaShizuku(this@MainActivity)
                        res.fold(
                            onSuccess = { out ->
                                if (out.startsWith("OK")) {
                                    a11yReady = true
                                    appendLog(I18n.t("android.shizuku.enabled"))
                                } else {
                                    appendLog(I18n.t("android.shizuku.result", "output" to out))
                                }
                            },
                            onFailure = { err ->
                                appendLog(I18n.t("android.shizuku.failed", "error" to (err.message ?: "")))
                            },
                        )
                    } else {
                        appendLog(I18n.t("android.a11y.off"))
                    }
                }

                if (!a11yReady) {
                    GeminiFocusAccessibilityService.notifyConfigChanged()
                    if (launchShizukuApp()) {
                        val msg = I18n.t("android.toast.launch_shizuku")
                        appendLog(msg)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    } else {
                        val msg = I18n.t("android.toast.enable_a11y")
                        appendLog(msg)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        openAccessibilitySettingsHighlightingSelf()
                    }
                    return@launch
                }

                // 2. Apply config & test server connection via Device Key Auth
                GeminiFocusAccessibilityService.notifyConfigChanged()
                val modeLabel = I18n.t("auth.mode.device_key")
                appendLog(I18n.t("auth.test.testing", "url" to cfg.normalizedServerUrl, "mode" to modeLabel))
                val result = tester.testConnection(cfg)
                result.fold(
                    onSuccess = { snap ->
                        appendLog(
                            I18n.t(
                                "auth.test.connected",
                                "mode" to modeLabel,
                                "sessions" to snap.activeSessions,
                                "calls" to snap.calls.size,
                            ),
                        )
                        launchGeminiApp()
                    },
                    onFailure = { err ->
                        appendLog(I18n.t("auth.test.failed", "error" to (err.message ?: "")))
                    },
                )
            } finally {
                startBigBtn.isEnabled = true
                startBigBtn.text = I18n.t("android.action.start")
                refreshStatus()
            }
        }
    }

    private fun launchShizukuApp(): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun openAccessibilitySettingsHighlightingSelf() {
        val componentName = ComponentName(
            packageName,
            GeminiFocusAccessibilityService::class.java.name,
        ).flattenToString()
        val args = Bundle().apply {
            putString(":settings:fragment_args_key", componentName)
        }
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", componentName)
            putExtra(":settings:show_fragment_args", args)
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun launchGeminiApp() {
        val intent = packageManager.getLaunchIntentForPackage(GEMINI_LAUNCHER_PACKAGE)
            ?: packageManager.getLaunchIntentForPackage(GOOGLE_APP_PACKAGE)
        if (intent != null) {
            appendLog(I18n.t("android.action.launching_gemini"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            appendLog(I18n.t("android.action.gemini_not_found"))
        }
    }

    private fun readCurrentConfig(): GeminiTraceConfig {
        val urlText = if (advancedMode) serverUrlAdvInput.text.toString() else serverUrlSimpleInput.text.toString()
        val parsedRefresh = if (::liveRefreshInput.isInitialized) {
            liveRefreshInput.text.toString().trim().toLongOrNull()
        } else {
            null
        } ?: GeminiTraceConfig.DEFAULT_LIVE_REFRESH_MS
        return GeminiTraceConfig(
            serverUrl = urlText,
            onlyOverGemini = onlyOverGeminiCheck.isChecked,
            language = selectedLanguage,
            liveRefreshIntervalMs = parsedRefresh.coerceIn(
                GeminiTraceConfig.MIN_LIVE_REFRESH_MS,
                GeminiTraceConfig.MAX_LIVE_REFRESH_MS,
            ),
        )
    }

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

    companion object {
        private const val STATE_ADVANCED_MODE = "advanced_mode"
        private const val GEMINI_LAUNCHER_PACKAGE = "com.google.android.apps.bard"
        private const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }
}
