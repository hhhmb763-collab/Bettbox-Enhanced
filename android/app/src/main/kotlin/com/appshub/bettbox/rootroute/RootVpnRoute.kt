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
    // Clone rules sit at 1000: below netd's 10000+ rules and below
    // any OEM per-user (ColorOS clone) rule in the 5000-9000 range
    // that could intercept user-999 traffic before 8001. The rule
    // only matches clone uids on iif lo, so main-user VPN and the
    // non-app rule are unaffected.
    private const val CLONE_PRIORITY = "1000"
    private const val LEGACY_CLONE_PRIORITY = "8001"
    private const val UID_RANGE = "0-9999"
    // AID_DNS_TETHER (1052) is Android's hotspot/tethering DNS proxy.
    // Its upstream queries must stay on the tether upstream network:
    // pulling them into the TUN makes dns-hijack answer hotspot
    // clients with fake-ip addresses (198.18.0.0/15) that their
    // forwarded traffic can never reach, so clients report the
    // hotspot as "no internet". Exclude 1052 from the non-app rule.
    private const val TETHER_DNS_UID = "1052"
    private val NON_APP_RANGES = listOf("0-1051", "1053-9999")
    private const val FALLBACK_TABLE = "2026"
    private const val VPN_IPV4 = "198.51.100.1"
    private const val VPN_IPV6 = "fdfe:dcba:9876::1"

    data class Result(val ok: Boolean, val message: String) {
        fun toMap(): Map<String, Any> = mapOf("ok" to ok, "message" to message)
    }

    fun checkRoot(): Result {
        val res = runSu("id; echo ---; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.oplus.version.base; getprop ro.build.display.id", timeoutSec = 20)
        return when {
            res == null -> Result(false, "su not found or timed out")
            res.first == 0 && res.second.contains("uid=0") ->
                Result(true, "[exit=${res.first}]\n${res.second.trim()}")
            else -> Result(false, "[exit=${res.first}] root denied:\n${res.second.trim()}")
        }
    }

    fun start(): Result {
        val res = runSuScript(
            startScript(
                NON_APP_RANGES,
                PRIORITY,
                listOf("0"),
                "非App进程路由",
                bypassUids = listOf(TETHER_DNS_UID),
            ),
            timeoutSec = 60,
        ) ?: return Result(false, "su not found or timed out")
        Log.i(TAG, "start exit=${res.first}")
        if (res.first != 0) {
            val cleanup = runSuScript(cleanupScript(), timeoutSec = 20)
            return Result(
                false,
                "[exit=${res.first}]\n${res.second.trim()}\n[cleanup exit=${cleanup?.first}]\n${cleanup?.second?.trim() ?: ""}",
            )
        }
        return Result(true, "[exit=${res.first}]\n${res.second.trim()}")
    }

    /**
     * Full diagnostic snapshot without changing any route: device,
     * complete ip rule tables, TUN state, per-uid route checks,
     * DNS settings and firewall OUTPUT rules. Output is returned
     * untruncated for the diagnostic log/report.
     */
    fun diagnose(uids: List<Int>): Result {
        val allUids = (listOf(0, android.os.Process.myUid()) + uids).distinct()
        val res = runSuScript(diagnoseScript(allUids), timeoutSec = 60)
            ?: return Result(false, "su not found or timed out")
        return Result(res.first == 0, "[exit=${res.first}]\n${res.second.trim()}")
    }

    /**
     * ColorOS app clones run as another Android user (999, sometimes
     * 10), so the main user's VpnService access control cannot see
     * them and their traffic bypasses the VPN. Enumerate clone apps
     * with root: lines of "userId packageName uid".
     */
    fun clonePackages(): Result {
        val script = """
            for u in 999 10; do
              pm list packages --user ${'$'}u -U 2>/dev/null | while read -r line; do
                echo "${'$'}u ${'$'}line"
              done
            done
        """.trimIndent()
        val res = runSuScript(script, timeoutSec = 30)
            ?: return Result(false, "su not found or timed out")
        if (res.first != 0) return Result(false, res.second.trim().ifEmpty { "pm list failed" })
        val regex = Regex("""^(\d+) package:(\S+) uid:(\d+)$""")
        val lines = res.second.lineSequence().mapNotNull { line ->
            regex.find(line.trim())?.let { "${it.groupValues[1]} ${it.groupValues[2]} ${it.groupValues[3]}" }
        }.toList()
        return Result(true, lines.joinToString("\n"))
    }

    /** Routes the given clone app uids into the running VPN TUN. */
    fun startClone(uids: List<Int>): Result {
        if (uids.isEmpty()) return Result(true, "no clone uids to route")
        val distinct = uids.distinct()
        val ranges = distinct.map { "$it-$it" }
        val res = runSuScript(
            startScript(
                ranges,
                CLONE_PRIORITY,
                distinct.map { it.toString() },
                "分身路由",
            ),
            timeoutSec = 60,
        ) ?: return Result(false, "su not found or timed out")
        Log.i(TAG, "startClone exit=${res.first}")
        if (res.first != 0) {
            val cleanup = runSuScript(cloneCleanupScript(), timeoutSec = 20)
            return Result(
                false,
                "[exit=${res.first}]\n${res.second.trim()}\n[cleanup exit=${cleanup?.first}]\n${cleanup?.second?.trim() ?: ""}",
            )
        }
        return Result(true, "[exit=${res.first}]\n${res.second.trim()}")
    }

    fun stopClone(): Result {
        val res = runSuScript(
            cloneCleanupScript() +
                "\necho '--- ip rule after clone cleanup (relevant) ---'\n" +
                "ip rule show | grep -E '^[[:space:]]*(0|1000|8000|8001):' || true",
            timeoutSec = 20,
        ) ?: return Result(false, "su not found or timed out")
        return Result(res.first == 0, "[exit=${res.first}]\n${res.second.trim()}")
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
            if ip rule show 2>/dev/null | grep -qE "uidrange ($UID_RANGE|0-1051|1053-9999)|^[[:space:]]*($CLONE_PRIORITY|$LEGACY_CLONE_PRIORITY):.*iif lo uidrange"; then
              $cleanup
              ${cloneCleanupScript()}
            else
              echo "no stale rule"
            fi
            echo "--- ip rule ---"
            ip rule show
        """.trimIndent()
        val res = runSuScript(script, timeoutSec = 20)
            ?: return Result(false, "su not found or timed out")
        return Result(res.first == 0, "[exit=${res.first}]\n${res.second.trim()}")
    }

    fun stop(): Result {
        val res = runSuScript(
            cleanupScript() + "\n" + cloneCleanupScript() +
                "\necho '--- ip rule after cleanup (relevant) ---'\n" +
                "ip rule show | grep -E '^[[:space:]]*(0|1000|8000|8001):' || true\n" +
                "echo '--- ip -6 rule after cleanup (relevant) ---'\n" +
                "ip -6 rule show | grep -E '^[[:space:]]*(0|1000|8000|8001):' || true",
            timeoutSec = 20,
        ) ?: return Result(false, "su not found or timed out")
        Log.i(TAG, "stop exit=${res.first}")
        return Result(res.first == 0, "[exit=${res.first}]\n${res.second.trim()}")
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
        for R in $UID_RANGE 0-1051 1053-9999; do
          ip rule del priority $PRIORITY iif lo uidrange ${'$'}R 2>/dev/null
          ip rule del priority $PRIORITY uidrange ${'$'}R 2>/dev/null
          ip -6 rule del priority $PRIORITY iif lo uidrange ${'$'}R 2>/dev/null
          ip -6 rule del priority $PRIORITY uidrange ${'$'}R 2>/dev/null
        done
        ip route flush table $FALLBACK_TABLE 2>/dev/null
        ip -6 route flush table $FALLBACK_TABLE 2>/dev/null
        echo cleaned
    """.trimIndent()

    /**
     * Delete only our own clone rules (priority + iif lo + uidrange)
     * at [priority]. Deleting every rule at that priority could
     * remove OEM/system rules (e.g. tethering) sharing priority 1000.
     */
    private fun cleanupPriorityScript(priority: String): String = """
        for FAM in "" "-6"; do
          ip ${'$'}FAM rule show 2>/dev/null | awk -v p="$priority:" '${'$'}1==p && /iif lo/ && /uidrange/ {for(i=1;i<=NF;i++) if(${'$'}i=="uidrange") print ${'$'}(i+1)}' | while read -r R; do
            ip ${'$'}FAM rule del priority $priority iif lo uidrange "${'$'}R" 2>/dev/null
          done
        done
        echo cleaned
    """.trimIndent()

    /** Clone cleanup covers the current and the legacy priority. */
    private fun cloneCleanupScript(): String =
        cleanupPriorityScript(CLONE_PRIORITY) + "\n" +
            cleanupPriorityScript(LEGACY_CLONE_PRIORITY)

    private fun startScript(
        ranges: List<String>,
        priority: String,
        verifyUids: List<String>,
        label: String,
        bypassUids: List<String> = emptyList(),
    ): String {
        val addRules = ranges.joinToString("\n") { range ->
            "ip rule add priority $priority iif lo uidrange $range lookup \"\$TABLE\" || exit 23"
        }
        val addRules6 = ranges.joinToString("\n") { range ->
            "ip -6 rule add priority $priority iif lo uidrange $range lookup \"\$TABLE6\" 2>/dev/null || echo \"warn: ipv6 rule failed for $range\""
        }
        val cleanup = if (priority == PRIORITY) cleanupScript() else cloneCleanupScript()
        val verify = verifyUids.joinToString("\n") { uid ->
            """
            R=${'$'}(ip route get 8.8.8.8 uid $uid 2>&1 | head -n 1)
            echo "verify uid=$uid route: ${'$'}R"
            case "${'$'}R" in *"dev ${'$'}TUN"*) echo "verify uid=$uid OK";; *) echo "verify uid=$uid FAIL: not via ${'$'}TUN"; FAIL=1;; esac
            echo "verify uid=$uid dns-route: ${'$'}(ip route get 223.5.5.5 uid $uid 2>&1 | head -n 1)"
            """.trimIndent()
        }
        return """
        set -u
        echo "===== $label: 添加前路由全景 ====="
        echo "--- ip rule (before) ---"
        ip rule show 2>&1 | grep -E '^[[:space:]]*(0|1000|8000|8001):' ; echo "(ip rule 仅显示相关行，完整表见手动诊断)"
        echo "--- ip -6 rule (before) ---"
        ip -6 rule show 2>&1 | grep -E '^[[:space:]]*(0|1000|8000|8001):' ; echo "(ip -6 rule 仅显示相关行，完整表见手动诊断)"
        $cleanup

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
          TUN=${'$'}(ip -o link show 2>/dev/null | awk -F': ' '{print ${'$'}2}' | grep -E '^tun[0-9]+' | head -n 1)
        fi
        if [ -z "${'$'}TUN" ]; then
          echo "FAIL: VPN TUN interface not found; is the VPN running?"
          echo "--- ip -o addr ---"
          ip -o addr show 2>&1
          echo "--- ip -o link ---"
          ip -o link show 2>&1
          exit 21
        fi
        echo "tun=${'$'}TUN"
        echo "--- tun addr/link ---"
        ip addr show dev "${'$'}TUN" 2>&1
        ip -s link show dev "${'$'}TUN" 2>&1

        # Discover Android's VPN routing table (named after the TUN);
        # wait for its default route, else fall back to our table.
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
          ip route replace default dev "${'$'}TUN" table ${'$'}TABLE || { echo "FAIL: fallback route failed"; ip route show table all 2>&1 | grep -E "dev ${'$'}TUN" | head -n 20; exit 22; }
          echo "using fallback table ${'$'}TABLE"
        else
          echo "vpn table=${'$'}TABLE"
        fi
        echo "--- vpn table routes ---"
        ip route show table "${'$'}TABLE" 2>&1

        echo "===== $label: 添加规则 priority=$priority ranges=${ranges.joinToString(",")} ====="
        $addRules
        echo "--- ip rule (after) ---"
        ip rule show 2>&1 | grep -E '^[[:space:]]*(0|1000|8000|8001):' ; echo "(ip rule 仅显示相关行，完整表见手动诊断)"
        echo "ipv4 uidrange ${ranges.joinToString(",")} -> table ${'$'}TABLE via ${'$'}TUN"

        echo "===== $label: 逐 uid 校验 ====="
        FAIL=0
        $verify
        if [ "${'$'}FAIL" != "0" ]; then
          echo "FAIL: 有 uid 未经 ${'$'}TUN，见上面 verify 行；检查 ip rule 中 priority<$priority 的规则是否截走流量"
          exit 25
        fi

        # IPv6 only when the VPN TUN really carries IPv6.
        if ip -6 -o addr show dev "${'$'}TUN" 2>/dev/null | grep -qi '$VPN_IPV6'; then
          TABLE6=${'$'}(ip -6 route show table all 2>/dev/null | grep -E "^default .* dev ${'$'}TUN( |${'$'})" | grep -oE 'table [0-9]+' | awk '{print ${'$'}2}' | head -n 1)
          if [ -z "${'$'}TABLE6" ]; then
            TABLE6=$FALLBACK_TABLE
            ip -6 route add default dev "${'$'}TUN" table ${'$'}TABLE6 2>/dev/null
          fi
          $addRules6
          echo "ipv6 uidrange ${ranges.joinToString(",")} -> table ${'$'}TABLE6 via ${'$'}TUN"
          echo "--- ip -6 rule (after) ---"
          ip -6 rule show 2>&1 | grep -E '^[[:space:]]*(0|1000|8000|8001):' ; echo "(ip -6 rule 仅显示相关行，完整表见手动诊断)"
        else
          echo "vpn ipv6 not present, ipv4 only"
        fi
        echo "===== $label: 热点 DNS 放行校验 ====="
        ${bypassUids.joinToString("\n") { uid -> bypassVerifyScript(uid) }}
        echo "===== $label: DNS 与防火墙 ====="
        ${dnsDiagScript()}
        ${firewallDiagScript()}
        echo "===== $label: 完成 OK ====="
        exit 0
        """.trimIndent()
    }

    /** Hotspot DNS proxy must not route via the TUN (see TETHER_DNS_UID). */
    private fun bypassVerifyScript(uid: String): String = """
        R=${'$'}(ip route get 8.8.8.8 uid $uid 2>&1 | head -n 1)
        echo "verify bypass uid=$uid (热点DNS代理) route: ${'$'}R"
        case "${'$'}R" in *"dev ${'$'}TUN"*) echo "WARN: 热点DNS代理 uid=$uid 仍经 ${'$'}TUN，热点客户端可能拿到 fake-ip 显示网络不可用";; *) echo "verify bypass uid=$uid OK: 未经 ${'$'}TUN";; esac
        echo "verify bypass uid=$uid dns-route: ${'$'}(ip route get 223.5.5.5 uid $uid 2>&1 | head -n 1)"
    """.trimIndent()

    /** Tethering state so a hotspot failure can be located from one report. */
    private fun tetherDiagScript(): String = """
        echo "--- 热点接口 ---"
        ip -o addr show 2>&1 | grep -E ' (ap|wlan|rndis|usb|ncm)[0-9]* ' || echo "no tether interface addr found"
        echo "--- 热点策略路由 (iif ap/wlan/rndis/usb) ---"
        ip rule show 2>&1 | grep -E 'iif (ap|wlan|rndis|usb|ncm)' || echo "no tether ip rule found"
        ip -6 rule show 2>&1 | grep -E 'iif (ap|wlan|rndis|usb|ncm)' || true
        echo "--- 热点 DNS 代理 uid $TETHER_DNS_UID 路由 ---"
        echo "route uid=$TETHER_DNS_UID: ${'$'}(ip route get 8.8.8.8 uid $TETHER_DNS_UID 2>&1 | head -n 1)"
        echo "dns-route uid=$TETHER_DNS_UID: ${'$'}(ip route get 223.5.5.5 uid $TETHER_DNS_UID 2>&1 | head -n 1)"
        echo "--- iptables nat/FORWARD (tether) ---"
        iptables -t nat -S 2>&1 | grep -iE 'tether|MASQUERADE' | head -n 40
        iptables -S FORWARD 2>&1 | head -n 20
        iptables -t nat -L -n -v 2>&1 | grep -iE 'tether|MASQUERADE' | head -n 20
        getprop 2>/dev/null | grep -iE 'tether' | head -n 10
    """.trimIndent()

    private fun dnsDiagScript(): String = """
        echo "--- DNS settings ---"
        echo "private_dns_mode=${'$'}(settings get global private_dns_mode 2>/dev/null)"
        echo "private_dns_specifier=${'$'}(settings get global private_dns_specifier 2>/dev/null)"
        getprop 2>/dev/null | grep -iE 'dns' | head -n 20
        echo "--- resolv.conf ---"
        cat /etc/resolv.conf 2>&1 | head -n 10
    """.trimIndent()

    private fun firewallDiagScript(): String = """
        echo "--- iptables OUTPUT (owner/999/REJECT/DROP) ---"
        iptables -S OUTPUT 2>&1 | grep -iE 'owner|999|REJECT|DROP' | head -n 40
        echo "--- iptables mangle OUTPUT (owner/999) ---"
        iptables -t mangle -S OUTPUT 2>&1 | grep -iE 'owner|999' | head -n 40
        echo "--- ip6tables OUTPUT (owner/999/REJECT/DROP) ---"
        ip6tables -S OUTPUT 2>&1 | grep -iE 'owner|999|REJECT|DROP' | head -n 40
    """.trimIndent()

    private fun diagnoseScript(uids: List<Int>): String {
        val checks = uids.joinToString("\n") { uid ->
            """
            echo "route uid=$uid: ${'$'}(ip route get 8.8.8.8 uid $uid 2>&1 | head -n 1)"
            echo "dns-route uid=$uid: ${'$'}(ip route get 223.5.5.5 uid $uid 2>&1 | head -n 1)"
            """.trimIndent()
        }
        return """
        set -u
        echo "===== 诊断快照 ====="
        echo "time=${'$'}(date '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null)"
        echo "model=${'$'}(getprop ro.product.model) android=${'$'}(getprop ro.build.version.release) sdk=${'$'}(getprop ro.build.version.sdk)"
        echo "coloros=${'$'}(getprop ro.oplus.version.base) display=${'$'}(getprop ro.build.display.id)"
        id
        echo "--- ip rule ---"
        ip rule show 2>&1
        echo "--- ip -6 rule ---"
        ip -6 rule show 2>&1
        echo "--- tun interfaces ---"
        ip -o addr show 2>&1 | grep -E 'tun|$VPN_IPV4' || echo "no tun addr found"
        ip -o link show 2>&1 | grep -E 'tun' || echo "no tun link found"
        TUN=${'$'}(ip -o addr show 2>/dev/null | grep -w '$VPN_IPV4' | awk '{print ${'$'}2}' | head -n 1)
        if [ -n "${'$'}TUN" ]; then
          echo "tun=${'$'}TUN"
          ip addr show dev "${'$'}TUN" 2>&1
          ip -s link show dev "${'$'}TUN" 2>&1
          echo "--- vpn table routes ---"
          ip route show table "${'$'}TUN" 2>&1
        else
          echo "VPN TUN not present (VPN not running?)"
        fi
        echo "===== 逐 uid 路由校验 (uid 0 / 本应用 / 分身) ====="
        $checks
        echo "===== DNS ====="
        ${dnsDiagScript()}
        echo "--- DNS 解析测试 (root uid 0 路径) ---"
        nslookup www.baidu.com 223.5.5.5 2>&1 | head -n 15 || echo "nslookup unavailable/failed exit=${'$'}?"
        ping -c 1 -W 2 223.5.5.5 2>&1 | head -n 5 || echo "ping 223.5.5.5 failed exit=${'$'}?"
        echo "===== 热点 ====="
        ${tetherDiagScript()}
        echo "===== 防火墙 ====="
        ${firewallDiagScript()}
        echo "===== 诊断快照完成 ====="
        exit 0
        """.trimIndent()
    }
}
