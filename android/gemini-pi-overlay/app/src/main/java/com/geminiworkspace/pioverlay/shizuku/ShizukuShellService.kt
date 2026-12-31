package com.geminiworkspace.pioverlay.shizuku

import android.content.Context
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in the privileged (UID 2000 ADB / UID 0 Root) process.
 */
@Keep
class ShizukuShellService : IShellUserService.Stub {

    constructor() : super()

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String?): String {
        if (command.isNullOrBlank()) return "ERR: empty command"
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val code = process.waitFor()
            if (code == 0) {
                "OK\n$output".trimEnd()
            } else {
                "ERR($code)\n$output".trimEnd()
            }
        } catch (t: Throwable) {
            "ERR: ${t.message}"
        }
    }
}
