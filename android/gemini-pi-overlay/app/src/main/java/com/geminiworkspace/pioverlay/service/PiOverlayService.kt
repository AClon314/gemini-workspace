package com.geminiworkspace.pioverlay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.geminiworkspace.pioverlay.data.ActivityStreamClient
import com.geminiworkspace.pioverlay.data.ConfigStore
import com.geminiworkspace.pioverlay.data.PiOverlayConfig
import com.geminiworkspace.pioverlay.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class PiOverlayService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var streamClient: ActivityStreamClient
    private lateinit var overlayController: OverlayController
    private val activeConfig = MutableStateFlow(PiOverlayConfig())

    override fun onCreate() {
        super.onCreate()
        configStore = ConfigStore(this)
        streamClient = ActivityStreamClient(serviceScope)
        overlayController = OverlayController(this) {
            stopSelf()
        }

        ensureNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        _isRunning.value = true

        serviceScope.launch {
            combine(
                activeConfig,
                GeminiFocusAccessibilityService.isServiceConnected,
                GeminiFocusAccessibilityService.foregroundPackage,
            ) { cfg, accessibilityOn, fgPkg ->
                if (!cfg.onlyOverGemini || !accessibilityOn) {
                    true
                } else {
                    GeminiFocusAccessibilityService.isTargetGeminiPackage(fgPkg, cfg.includeGoogleApp)
                }
            }.collect { shouldShow ->
                overlayController.setVisible(shouldShow)
            }
        }

        serviceScope.launch {
            streamClient.state.collect { uiState ->
                overlayController.render(uiState)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val cfg = configStore.load()
        activeConfig.value = cfg
        streamClient.start(cfg)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning.value = false
        streamClient.stop()
        overlayController.destroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Gemini Pi Overlay",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the Gemini MCP pseudo-overlay connected."
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PiOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Gemini Pi Overlay active")
            .setContentText("Shows over Gemini when MCP tool calls run")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "gw_pi_overlay"
        private const val NOTIFICATION_ID = 7676
        const val ACTION_STOP = "com.geminiworkspace.pioverlay.ACTION_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, PiOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PiOverlayService::class.java))
        }
    }
}
