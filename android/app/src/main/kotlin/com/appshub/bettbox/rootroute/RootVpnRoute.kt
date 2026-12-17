package com.appshub.bettbox.rootroute

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Routes non-app processes into the original Bettbox VPN (root).
 *
 * Android's VpnService only captures app uids (>= 10000), so a chroot
 * Ubuntu or other non-app process (root/system/shell uids) bypasses
 * the VPN and cannot use the proxy. With root we add one policy
 * routing rule: iif lo uidrange 0-9999 lookup <VPN table>, so those
 * (iif lo = locally generated only; hotspot/tethering forwarded
 * packets enter via the AP interface and must not be pulled into
 * the VPN, otherwise tethered devices lose internet)
 * processes enter the same VPN TUN as apps. The VPN, TUN and core
 * are unchanged; this app's own uid is an app uid and is not in the
 * range, so core outbound traffic cannot loop.
 *
 * The VPN table is discovered from the running TUN (the table whose
 * default route uses the TUN device, or Android's uidrange rule);
 * if that fails we fall back to our own table with a default route
 * via the TUN. IPv6 is routed the same way only when the VPN TUN
 * actually has the VPN IPv6 address.
 */
object RootVpnRoute {
    private const val TAG = "RootVpnRoute"
    private const val PRIORITY = "8000"
    private const val UID_RANGE = "0-9999"
    private const val FALLBACK_TABLE = "2026"
    private const val VPN_IPV4 = "198.51.100.1"
    private const val VPN_IPV6 = "fdfe:dcba:9876::1"

    data class Result(val ok: Boolean, val message: String) {
        fun toMap(): Map<String, Any> = mapOf("ok" to ok, "message" to message)
    }

    fun checkRoot(): Result {
        val res = runSu("id", timeoutSec = 20)
        return when {
            res == null -> Result(false, "su not found or timed out")
            res.first == 0 && res.second.contains("uid=0") ->
                Result(true, res.second.trim())
            else -> Result(false, "root denied: ${res.second.trim()}")
        }
    }

    fun start(): Result {
        val res = runSuScript(startScript(), timeoutSec = 30)
            ?: return Result(false, "su not found or timed out")
        Log.i(TAG, "start exit=${res.first} out=${res.second}")
        if (res.first != 0) {
            runSuScript(cleanupScript(), timeoutSec = 20)
            return Result(false, res.second.trim().ifEmpty { "ip rule failed" })
        }
        return Result(true, res.second.trim().ifEmpty { "route added" })
    }

    /**
     * If the app was killed without a normal stop, the kernel rule
     * survives while the TUN is gone. Remove it then; if the VPN is
     * still running (UI was only swiped away), keep the rule.
     */
    fun cleanupStale(): Result {
        val cleanup = cleanupScript().replace("echo cleaned", "echo stale rule removed")
        val script = """
            if ip -o addr show 2>/dev/null | grep -qw '$VPN_IPV4'; then
              echo "vpn running, keep rule"
              exit 0
            fi
            if ip rule show 2>/dev/null | grep -q "uidrange $UID_RANGE"; then
              $cleanup
            else
              echo "no stale rule"
            fi
        """.trimIndent()
        val res = runSuScript(script, timeoutSec = 20)
            ?: return Result(false, "su not found or timed out")
        return Result(res.first == 0, res.second.trim())
    }

    fun stop(): Result {
        val res = runSuScript(cleanupScript(), timeoutSec = 20)
            ?: return Result(false, "su not found or timed out")
        Log.i(TAG, "stop exit=${res.first} out=${res.second}")
        return Result(res.first == 0, res.second.trim().ifEmpty { "route removed" })
    }

    /** Shared su runner for RootAutoLaunch. */
    fun runSuCommand(command: String, timeoutSec: Long): Pair<Int, String>? =
        runSu(command, timeoutSec)

    // ------------------------------------------------------------------ su

    private fun runSu(command: String, timeoutSec: Long): Pair<Int, String>? {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = readAll(process, timeoutSec)
            if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            process.exitValue() to output
        } catch (e: Exception) {
            Log.w(TAG, "runSu failed", e)
            null
        }
    }

    private fun runSuScript(script: String, timeoutSec: Long): Pair<Int, String>? {
        return try {
            val process = ProcessBuilder("su", "-c", "sh")
                .redirectErrorStream(true)
                .start()
            process.outputStream.bufferedWriter().use { it.write(script) }
            val output = readAll(process, timeoutSec)
            if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            process.exitValue() to output
        } catch (e: Exception) {
            Log.w(TAG, "runSuScript failed", e)
            null
        }
    }

    private fun readAll(process: Process, timeoutSec: Long = 30): String {
        val sb = StringBuilder()
        val reader = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).forEachLine {
                    synchronized(sb) { sb.appendLine(it) }
                }
            } catch (_: Exception) {
            }
        }
        reader.isDaemon = true
        reader.start()
        reader.join(timeoutSec * 1000)
        return synchronized(sb) { sb.toString() }
    }

    // -------------------------------------------------------------- scripts

    private fun cleanupScript(): String = """
        ip rule del priority $PRIORITY uidrange $UID_RANGE 2>/dev/null
        ip -6 rule del priority $PRIORITY uidrange $UID_RANGE 2>/dev/null
        ip route flush table $FALLBACK_TABLE 2>/dev/null
        ip -6 route flush table $FALLBACK_TABLE 2>/dev/null
        echo cleaned
    """.trimIndent()

    private fun startScript(): String = """
        set -u
        ${cleanupScript()}

        # Wait for the VPN TUN to come up (VPN start is async).
        TUN=""
        i=0
        while [ ${'$'}i -lt 25 ]; do
          TUN=${'$'}(ip -o addr show 2>/dev/null | grep -w '$VPN_IPV4' | awk '{print ${'$'}2}' | head -n 1)
          [ -n "${'$'}TUN" ] && break
          i=${'$'}((i+1))
          sleep 0.2
        done
        if [ -z "${'$'}TUN" ]; then
          # Fallback: a tun device with a default route in some table.
          TUN=${'$'}(ip -o link show 2>/dev/null | awk -F': ' '{print ${'$'}2}' | grep -E '^tun[0-9]+' | head -n 1)
        fi
        if [ -z "${'$'}TUN" ]; then
          echo "VPN TUN interface not found; is the VPN running?"
          exit 21
        fi
        echo "tun=${'$'}TUN"

        # Discover Android's VPN routing table: the table whose
        # default route goes via the TUN, else the table Android
        # already uses for app uidranges into the VPN.
        # Android names the VPN table after the TUN device itself,
        # but the table may lag the interface by a moment on first
        # start, so wait for its default route instead of guessing
        # another table (a wrong table silently routes direct).
        TABLE=""
        i=0
        while [ ${'$'}i -lt 25 ]; do
          if ip route show table "${'$'}TUN" 2>/dev/null | grep -qE "^default .* dev ${'$'}TUN( |${'$'})"; then
            TABLE=${'$'}TUN
            break
          fi
          i=${'$'}((i+1))
          sleep 0.2
        done
        if [ -z "${'$'}TABLE" ]; then
          TABLE=$FALLBACK_TABLE
          ip route replace default dev "${'$'}TUN" table ${'$'}TABLE || { echo "fallback route failed"; ip route show table all 2>/dev/null | grep -E "dev ${'$'}TUN" | head -n 5; exit 22; }
          echo "using fallback table ${'$'}TABLE"
        else
          echo "vpn table=${'$'}TABLE"
        fi

        ip rule add priority $PRIORITY iif lo uidrange $UID_RANGE lookup "${'$'}TABLE" || exit 23
        ip rule show | grep -E "uidrange $UID_RANGE" || exit 24
        echo "ipv4 uidrange $UID_RANGE -> table ${'$'}TABLE via ${'$'}TUN"
        echo "verify: ${'$'}(ip route get 8.8.8.8 uid 0 2>&1 | head -n 1)"
        ip route get 8.8.8.8 uid 0 2>/dev/null | grep -q "dev ${'$'}TUN" || { echo "verify failed: uid 0 not routed via ${'$'}TUN"; exit 25; }

        # IPv6 only when the VPN TUN really carries IPv6.
        if ip -6 -o addr show dev "${'$'}TUN" 2>/dev/null | grep -qi '$VPN_IPV6'; then
          TABLE6=${'$'}(ip -6 route show table all 2>/dev/null | grep -E "^default .* dev ${'$'}TUN( |${'$'})" | grep -oE 'table [0-9]+' | awk '{print ${'$'}2}' | head -n 1)
          if [ -z "${'$'}TABLE6" ]; then
            TABLE6=$FALLBACK_TABLE
            ip -6 route add default dev "${'$'}TUN" table ${'$'}TABLE6 2>/dev/null
          fi
          if ip -6 rule add priority $PRIORITY iif lo uidrange $UID_RANGE lookup "${'$'}TABLE6" 2>/dev/null; then
            echo "ipv6 uidrange $UID_RANGE -> table ${'$'}TABLE6 via ${'$'}TUN"
          else
            echo "warn: ipv6 rule failed, ipv6 non-app traffic may go direct"
          fi
        else
          echo "vpn ipv6 not present, ipv4 only"
        fi
        exit 0
    """.trimIndent()
}
