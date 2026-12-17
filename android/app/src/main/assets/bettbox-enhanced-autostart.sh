#!/system/bin/sh
# Bettbox Enhanced 自启动 (service.d 版, 带诊断日志)
# 由 Bettbox Enhanced 的「Root 开机自启动」开关安装到 /data/adb/service.d/bettbox-enhanced.sh
# 日志: /data/adb/service.d/bettbox-enhanced.log, 只保留本次启动的信息
# 软重启修复: 先停掉残留实例 -> 等底层默认路由恢复 -> 再启动 -> TCP 连通性测试, 不通自动重启一次。
PKG=io.github.hhhmb763collab.bettboxenhanced
TEMP_ACT="$PKG/com.appshub.bettbox.TempActivity"
MAIN_ACT="$PKG/com.appshub.bettbox.MainActivity"

case "$0" in
  */*) DIR=${0%/*}; [ -n "$DIR" ] || DIR=/ ;;
  *)   DIR=$(pwd) ;;
esac
LOG="$DIR/bettbox-enhanced.log"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG" 2>/dev/null; }

run() {
  log "CMD: $*"
  OUT=$("$@" 2>&1); RC=$?
  [ -n "$OUT" ] && echo "$OUT" | while IFS= read -r line; do log "  | $line"; done
  log "  -> rc=$RC"
  return $RC
}

tun_list() { ls /sys/class/net 2>/dev/null | grep -E '^(tun[0-9]+|utun[0-9]*|Meta)$' | tr '\n' ' '; }
pkg_pid()  { pidof "$PKG" 2>/dev/null; }
vpn_flag() {
  for f in "/data/user/0/$PKG/shared_prefs/FlutterSharedPreferences.xml" "/data/data/$PKG/shared_prefs/FlutterSharedPreferences.xml"; do
    [ -f "$f" ] && grep -o 'name="flutter.is_vpn_running" value="[a-z]*"' "$f" 2>/dev/null | grep -o 'true\|false' && return 0
  done
  echo unknown
}
service_up() { dumpsys activity services --user 0 "$PKG" 2>/dev/null | grep -qE 'BettboxVpnService|BettboxService'; }
running_ok() {
  [ -n "$(pkg_pid)" ] || return 1
  [ -n "$(tun_list)" ] && return 0
  service_up && return 0
  return 1
}
state() { log "state: pid=$(pkg_pid) tun=[$(tun_list)] service=$(service_up && echo up || echo down) vpn_flag=$(vpn_flag) running_ok=$(running_ok && echo yes || echo no)"; }

user_unlocked() {
  [ "$(getprop sys.user.0.ce_available)" = "true" ] && return 0
  dumpsys user 2>/dev/null | grep -A15 'UserInfo{0' | grep -q RUNNING_UNLOCKED && return 0
  cmd user is-user-unlocked 0 2>/dev/null | grep -qi true && return 0
  return 1
}

underlying_route() { ip route show default 2>/dev/null | grep -v 'dev tun' | grep -v 'dev Meta' | head -1; }
wait_network() {
  n=0
  while [ -z "$(underlying_route)" ]; do
    [ $n -ge 120 ] && { log "WARN: underlying network timeout 120s, continue anyway"; return 1; }
    [ $((n % 15)) -eq 0 ] && log "waiting underlying network... ${n}s route=[$(ip route show default 2>/dev/null | tr '\n' ';')]"
    sleep 3; n=$((n+3))
  done
  log "underlying network ready after ${n}s: $(underlying_route)"
  sleep 3
  return 0
}

net_test() {
  command -v nc >/dev/null 2>&1 || { log "net_test: nc not found, skip"; return 0; }
  if nc -z -w 5 223.5.5.5 53 >/dev/null 2>&1; then log "net_test: tcp 223.5.5.5:53 OK"; return 0; fi
  if nc -z -w 5 1.1.1.1 443 >/dev/null 2>&1; then log "net_test: tcp 1.1.1.1:443 OK"; return 0; fi
  log "net_test: FAILED (223.5.5.5:53 and 1.1.1.1:443 unreachable)"
  return 1
}

stop_bettbox() {
  log "stopping Bettbox Enhanced for clean restart (soft-reboot stale state)"
  run am start --user 0 -a "$PKG.action.STOP" -n "$TEMP_ACT"
  n=0
  while [ $n -lt 10 ]; do
    [ -z "$(tun_list)" ] && ! service_up && break
    sleep 2; n=$((n+2))
  done
  if [ -n "$(tun_list)" ] || service_up; then
    log "STOP did not bring TUN down in 10s, force-stop"
    run am force-stop --user 0 "$PKG"
    sleep 3
  fi
  state
}

start_bettbox() {
  run am start --user 0 -a "$PKG.action.START" -n "$TEMP_ACT"
  n=0
  while [ $n -lt 20 ]; do
    running_ok && break
    sleep 5; n=$((n+5)); state
  done
  if ! running_ok; then
    log "TempActivity did not bring VPN up in 20s, fallback MainActivity"
    run am start --user 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$MAIN_ACT"
    n=0
    while [ $n -lt 25 ]; do
      running_ok && break
      sleep 5; n=$((n+5)); state
    done
  fi
  running_ok
}

if command -v flock >/dev/null 2>&1; then
  exec 9>"$DIR/.bettbox-enhanced.lock" 2>/dev/null
  flock -n 9 2>/dev/null || exit 0
fi

: > "$LOG" 2>/dev/null

log "================ bettbox-enhanced.sh start ================"
log "script=$0 dir=$DIR log=$LOG pwd=$(pwd) pid=$$"
log "id=$(id 2>/dev/null) context=$(id -Z 2>/dev/null)"
log "sdk=$(getprop ro.build.version.sdk) android=$(getprop ro.build.version.release) coloros=$(getprop ro.build.version.oplusrom) brand=$(getprop ro.product.brand) model=$(getprop ro.product.model)"
log "boot_completed=$(getprop sys.boot_completed) uptime=[$(cat /proc/uptime 2>/dev/null)]"

(
  n=0
  while [ "$(getprop sys.boot_completed)" != "1" ]; do
    [ $n -ge 300 ] && { log "WARN: boot_completed timeout 300s, continue anyway"; break; }
    [ $((n % 30)) -eq 0 ] && log "waiting boot_completed... ${n}s (now=$(getprop sys.boot_completed))"
    sleep 2; n=$((n+2))
  done
  log "boot_completed=$(getprop sys.boot_completed) after ${n}s"

  log "unlock check raw: sys.user.0.ce_available=[$(getprop sys.user.0.ce_available)]"
  log "unlock check raw: dumpsys user state -> [$(dumpsys user 2>/dev/null | grep -A15 'UserInfo{0' | grep -iE 'state|RUNNING' | tr '\n' ' ')]"
  n=0
  while ! user_unlocked; do
    [ $n -ge 600 ] && { log "WARN: unlock timeout 600s, continue anyway (CE storage may be unavailable)"; break; }
    [ $((n % 30)) -eq 0 ] && log "waiting first unlock... ${n}s"
    sleep 3; n=$((n+3))
  done
  log "user_unlocked=$(user_unlocked && echo yes || echo no) after ${n}s"

  sleep 10
  log "delay 10s done"

  run pm path --user 0 "$PKG"
  log "disabled_list: [$(pm list packages -d 2>/dev/null | grep "$PKG")]"
  PREF="/data/user/0/$PKG/shared_prefs/FlutterSharedPreferences.xml"
  if [ -f "$PREF" ]; then
    log "prefs: $(grep -o 'name="flutter\.\(autoLaunch\|is_vpn_running\)" value="[a-z]*"' "$PREF" 2>/dev/null | tr '\n' ' ')"
  else
    log "prefs: $PREF NOT FOUND"
  fi
  SNAP="/data/user/0/$PKG/shared_prefs/cold_start.xml"
  if [ -f "$SNAP" ]; then
    log "cold_start snapshot: exists size=$(wc -c < "$SNAP" 2>/dev/null)"
  else
    log "cold_start snapshot: NOT FOUND (需先手动打开 Bettbox Enhanced 成功连接一次)"
  fi
  state
  log "ip route: [$(ip route show default 2>/dev/null | tr '\n' ';')]"

  run dumpsys deviceidle whitelist +"$PKG"
  run cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow
  run cmd appops set "$PKG" RUN_IN_BACKGROUND allow
  run cmd appops set "$PKG" START_FOREGROUND allow
  run am set-standby-bucket "$PKG" active
  run pm enable --user 0 "$PKG"
  run cmd package unsuspend --user 0 "$PKG"
  run cmd activity unfreeze "$PKG"
  log "appops: [$(cmd appops get "$PKG" 2>/dev/null | grep -E 'RUN_IN_BACKGROUND|RUN_ANY_IN_BACKGROUND|START_FOREGROUND|ACTIVATE_VPN|ESTABLISH_VPN' | tr '\n' ';')]"
  log "standby_bucket: [$(am get-standby-bucket "$PKG" 2>&1)]"
  log "deviceidle_whitelist: [$(dumpsys deviceidle whitelist 2>/dev/null | grep "$PKG")]"

  if running_ok || [ -n "$(tun_list)" ]; then
    stop_bettbox
  fi

  wait_network

  start_bettbox
  NET_RC=1
  if running_ok; then
    sleep 5
    if ! net_test; then
      log "VPN up but no connectivity, restart Bettbox Enhanced once"
      stop_bettbox
      wait_network
      start_bettbox
      sleep 5
      net_test
      NET_RC=$?
    else
      NET_RC=0
    fi
  fi

  state
  log "ip route: [$(ip route show default 2>/dev/null | tr '\n' ';')]"
  if running_ok && [ "${NET_RC:-1}" = "0" ]; then
    log "RESULT: SUCCESS Bettbox Enhanced VPN is up and connectivity OK"
  elif running_ok; then
    log "RESULT: SUCCESS_BUT_NET_TEST_FAIL VPN up but TCP test failed"
    log "HINT: TUN/服务都在但流量不通 -> 看节点是否可用、DNS 设置、私人 DNS"
  else
    log "RESULT: FAILED Bettbox Enhanced VPN not up"
    if [ -z "$(pkg_pid)" ]; then
      log "HINT: 进程没起来 -> 看上面 am 输出, 并允许自动启动/后台活动/关联启动, 最近任务里锁定"
    elif [ "$(vpn_flag)" = "false" ]; then
      log "HINT: 进程活着但 vpn_flag=false -> 确认已导入配置、手动连接成功过、且开启自动连接"
    else
      log "HINT: 进程活着且 vpn_flag=true 但无 TUN/服务 -> 手动打开 Bettbox Enhanced 看报错"
    fi
  fi
  log "================ bettbox-enhanced.sh end ================"
) &
log "background worker started, parent exit"
