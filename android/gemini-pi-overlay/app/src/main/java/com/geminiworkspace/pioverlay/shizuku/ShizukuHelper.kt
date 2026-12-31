package com.geminiworkspace.pioverlay.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.geminiworkspace.pioverlay.BuildConfig
import com.geminiworkspace.pioverlay.service.GeminiFocusAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

data class ShizukuStatus(
    val binderAlive: Boolean,
    val permissionGranted: Boolean,
    val uid: Int?,
    val preV11: Boolean,
)

object ShizukuHelper {
    const val REQUEST_CODE = 7677

    fun currentStatus(): ShizukuStatus {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            return ShizukuStatus(binderAlive = false, permissionGranted = false, uid = null, preV11 = false)
        }
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        val granted = !preV11 &&
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        val uid = if (granted) runCatching { Shizuku.getUid() }.getOrNull() else null
        return ShizukuStatus(
            binderAlive = true,
            permissionGranted = granted,
            uid = uid,
            preV11 = preV11,
        )
    }

    fun requestPermission(): String {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            return "Shizuku service is not running. Start Shizuku first."
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            return "Shizuku v11+ is required."
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            return "Shizuku permission already granted."
        }
        if (Shizuku.shouldShowRequestPermissionRationale()) {
            return "Permission previously denied permanently; enable it in Shizuku Manager."
        }
        Shizuku.requestPermission(REQUEST_CODE)
        return "Requested Shizuku permission…"
    }

    /**
     * Uses a Shizuku UserService (UID 2000 ADB / UID 0 Root) to:
     * 1. Bypass Android 13+ sideload ACCESS_RESTRICTED_SETTINGS.
     * 2. Append GeminiFocusAccessibilityService to enabled_accessibility_services without
     *    overwriting the user's other accessibility services.
     * 3. Set accessibility_enabled=1.
     */
    suspend fun enableAccessibilityViaShizuku(context: Context): Result<String> =
        withContext(Dispatchers.IO) {
            val status = currentStatus()
            if (!status.binderAlive) {
                return@withContext Result.failure(IllegalStateException("Shizuku is not running."))
            }
            if (!status.permissionGranted) {
                return@withContext Result.failure(IllegalStateException("Shizuku permission not granted."))
            }

            val pkg = context.packageName
            val component = "$pkg/${GeminiFocusAccessibilityService::class.java.name}"

            // Preserve any existing enabled accessibility services when appending ours
            val script = """
                appops set $pkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true
                CURR=${'$'}(settings get secure enabled_accessibility_services)
                if [ "${'$'}CURR" = "null" ] || [ -z "${'$'}CURR" ]; then
                  NEXT="$component"
                else
                  case ":${'$'}CURR:" in
                    *":$component:"*) NEXT="${'$'}CURR" ;;
                    *) NEXT="${'$'}CURR:$component" ;;
                  esac
                fi
                settings put secure enabled_accessibility_services "${'$'}NEXT"
                settings put secure accessibility_enabled 1
            """.trimIndent()

            runShellViaUserService(context, script)
        }

    private suspend fun runShellViaUserService(context: Context, command: String): Result<String> {
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        return runCatching {
            withTimeout(10_000L) {
                suspendCancellableCoroutine { cont ->
                    var finished = false
                    lateinit var connection: ServiceConnection
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            if (finished) return
                            finished = true
                            val result = try {
                                val shell = IShellUserService.Stub.asInterface(service)
                                shell.exec(command)
                            } catch (t: Throwable) {
                                "ERR: ${t.message}"
                            } finally {
                                runCatching { Shizuku.unbindUserService(args, connection, true) }
                            }
                            if (cont.isActive) {
                                cont.resume(result)
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (!finished && cont.isActive) {
                                finished = true
                                cont.resume("ERR: UserService disconnected before execution")
                            }
                        }
                    }

                    cont.invokeOnCancellation {
                        runCatching { Shizuku.unbindUserService(args, connection, true) }
                    }

                    Shizuku.bindUserService(args, connection)
                }
            }
        }
    }
}
