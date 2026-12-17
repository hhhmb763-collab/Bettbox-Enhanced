package com.appshub.bettbox.rootroute

import android.content.Context
import android.util.Base64
import android.util.Log

/**
 * Root boot autostart (Bettbox Enhanced): installs the bundled
 * service.d script so KernelSU/Magisk/APatch start the app at boot
 * with the highest priority, instead of the normal BOOT_COMPLETED
 * receiver. Mutually exclusive with the normal auto-launch toggle;
 * the Dart side enforces that, and BootReceiver also skips when
 * this is enabled.
 */
object RootAutoLaunch {
    private const val TAG = "RootAutoLaunch"
    private const val SCRIPT_ASSET = "bettbox-enhanced-autostart.sh"
    private const val SCRIPT_PATH = "/data/adb/service.d/bettbox-enhanced.sh"

    fun setEnabled(context: Context, enabled: Boolean): RootVpnRoute.Result {
        return if (enabled) install(context) else remove()
    }

    private fun install(context: Context): RootVpnRoute.Result {
        val script = try {
            context.assets.open(SCRIPT_ASSET).bufferedReader().readText()
        } catch (e: Exception) {
            return RootVpnRoute.Result(false, "read script asset failed: ${e.message}")
        }
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = """
            mkdir -p /data/adb/service.d && \
            echo '$encoded' | base64 -d > $SCRIPT_PATH && \
            chmod 755 $SCRIPT_PATH && \
            ls -l $SCRIPT_PATH
        """.trimIndent()
        val res = RootVpnRoute.runSuCommand(command, timeoutSec = 20)
            ?: return RootVpnRoute.Result(false, "su not found or timed out")
        Log.i(TAG, "install exit=${res.first} out=${res.second}")
        return RootVpnRoute.Result(
            res.first == 0,
            if (res.first == 0) "installed $SCRIPT_PATH\n${res.second.trim()}"
            else res.second.trim().ifEmpty { "install failed" },
        )
    }

    private fun remove(): RootVpnRoute.Result {
        val res = RootVpnRoute.runSuCommand("rm -f $SCRIPT_PATH && echo removed", timeoutSec = 20)
            ?: return RootVpnRoute.Result(false, "su not found or timed out")
        Log.i(TAG, "remove exit=${res.first} out=${res.second}")
        return RootVpnRoute.Result(res.first == 0, res.second.trim())
    }
}
