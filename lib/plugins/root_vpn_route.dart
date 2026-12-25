import 'dart:async';

import 'package:bett_box/common/preferences.dart';
import 'package:bett_box/common/system.dart';
import 'package:bett_box/plugins/clone_apps.dart';
import 'package:bett_box/plugins/service.dart';
import 'package:flutter/foundation.dart';
import 'package:package_info_plus/package_info_plus.dart';

export 'package:bett_box/plugins/clone_apps.dart';

/// "Non-app processes via VPN" (Android only, Bettbox Enhanced).
///
/// The stock VPN only captures app uids, so processes that are not
/// Android apps (e.g. a chroot Ubuntu running as root) bypass it.
/// When this toggle is on, starting the proxy first checks root
/// (reminding the user to grant it), starts the original VPN as
/// usual, then uses root to add a policy-routing rule that sends
/// non-app uids into the VPN TUN as well. No other capture engine
/// is involved; the VPN and core stay exactly as upstream.
///
/// When off, nothing here runs: no root check, no routing rule.
///
/// This feature has its own log (separate from the core log) so the
/// user can see exactly what happened: toggle changes, root check,
/// route add/remove and the root script output. It can be copied
/// or exported from Enhanced tools.
class RootVpnRoute {
  RootVpnRoute._();

  static const _enabledKey = 'root_non_app_vpn_route_enabled';
  static const _logsKey = 'root_non_app_vpn_route_logs';
  static const _maxLogs = 1000;
  static const _cloneDetectedKey = 'clone_apps_detected';
  static const _cloneCacheKey = 'clone_apps_cache';
  static const _coldStartSkipSystemProxyKey =
      'cold_start_skip_system_proxy';
  static const _coldStartCloneUidsKey = 'cold_start_clone_uids';
  static bool _cloneDetected = false;
  static List<CloneApp> _cloneCache = const [];

  /// Last enumerated clone apps, persisted across restarts so the
  /// VPN start path can decide without opening access control.
  static List<CloneApp> get cloneCache => List.unmodifiable(_cloneCache);

  static bool _enabled = false;
  static final List<String> _logs = [];
  static bool _logsLoaded = false;

  /// Bumped on every new log line so the log page can refresh.
  static final ValueNotifier<int> logRevision = ValueNotifier(0);

  static bool get enabledCached => system.isAndroid && _enabled;

  static Future<bool> get enabled async {
    await load();
    return enabledCached;
  }

  static Future<void> load() async {
    if (!system.isAndroid) return;
    final prefs = await preferences.sharedPreferencesCompleter.future;
    _enabled = prefs?.getBool(_enabledKey) ?? false;
    _cloneDetected = prefs?.getBool(_cloneDetectedKey) ?? false;
    _cloneCache = [
      for (final line in prefs?.getStringList(_cloneCacheKey) ?? const [])
        ?CloneApp.parseCache(line.toString()),
    ];
    if (!_logsLoaded) {
      _logsLoaded = true;
      _logs
        ..clear()
        ..addAll(prefs?.getStringList(_logsKey) ?? const []);
    }
  }

  static Future<void> setEnabled(bool value) async {
    _enabled = value;
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setBool(_enabledKey, value);
    log('开关${value ? '打开' : '关闭'}');
  }

  /// Persists the small amount of state the Kotlin cold-start path
  /// needs before Dart runs. The shared_preferences plugin stores
  /// the keys in FlutterSharedPreferences.xml with a "flutter."
  /// prefix, which ColdStart.kt reads directly.
  static Future<void> _persistColdStartPlan({
    bool? skipSystemProxy,
    Iterable<int>? cloneUids,
  }) async {
    final prefs = await preferences.sharedPreferencesCompleter.future;
    if (skipSystemProxy != null) {
      await prefs?.setBool(_coldStartSkipSystemProxyKey, skipSystemProxy);
    }
    if (cloneUids != null) {
      await prefs?.setString(_coldStartCloneUidsKey, cloneUids.join(','));
    }
  }

  /// Refreshes the cold-start plan from the current access-control
  /// settings and clone cache. Called when preferences are saved so
  /// a following root autostart does not use an outdated plan.
  static Future<void> updateColdStartPlan({
    required bool accessEnable,
    required bool acceptMode,
    required List<String> currentList,
  }) async {
    if (!system.isAndroid) return;
    await load();
    final checked = currentList.where(isCloneKey).toSet();
    final desired = _cloneCache.where((clone) {
      if (!accessEnable) return true;
      return acceptMode
          ? checked.contains(clone.key)
          : !checked.contains(clone.key);
    }).map((clone) => clone.uid).toList();
    final acceptList = accessEnable && acceptMode
        ? currentList
        : const <String>[];
    final rejectList = accessEnable && !acceptMode
        ? currentList
        : const <String>[];
    final covered = clonesCoveredByVpn(
      accessEnable: accessEnable,
      acceptMode: acceptMode,
      acceptList: acceptList,
      rejectList: rejectList,
      clones: _cloneCache,
    );
    await _persistColdStartPlan(
      skipSystemProxy: covered,
      cloneUids: desired,
    );
  }

  // ---------------------------------------------------------------- log

  static List<String> get logs => List.unmodifiable(_logs);

  static String get exportText => _logs.isEmpty
      ? '（暂无日志）'
      : _logs.join('\n');

  static void log(String message) {
    final now = DateTime.now();
    String two(int v) => v.toString().padLeft(2, '0');
    final stamp =
        '${now.year}-${two(now.month)}-${two(now.day)} '
        '${two(now.hour)}:${two(now.minute)}:${two(now.second)}';
    for (final line in message.split('\n')) {
      if (line.trim().isEmpty) continue;
      _logs.add('[$stamp] $line');
    }
    if (_logs.length > _maxLogs) {
      _logs.removeRange(0, _logs.length - _maxLogs);
    }
    logRevision.value++;
    _persistLogs();
  }

  static Future<void> _persistLogs() async {
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setStringList(_logsKey, List.of(_logs));
  }

  static Future<void> clearLogs() async {
    _logs.clear();
    _sessionStartIndex = 0;
    logRevision.value++;
    await _persistLogs();
  }

  /// Section header so a returned log can be read at a glance.
  static void logSection(String title) {
    log('========== $title ==========');
  }

  // ------------------------------------------------------- diagnostics

  /// Log index where the most recent start/stop session began, so
  /// the diagnostic report contains exactly that session.
  static int _sessionStartIndex = 0;
  static List<int> _lastCloneUids = const [];

  static void beginSession(String title) {
    _sessionStartIndex = _logs.length;
    logSection(title);
  }

  /// One-tap diagnostic report: header + the most recent session's
  /// full log (mode, lists, root output, rule tables, verifies).
  static Future<String> diagnosticReport() async {
    await load();
    var version = 'unknown';
    try {
      final info = await PackageInfo.fromPlatform();
      version = '${info.version}+${info.buildNumber}';
    } catch (_) {}
    final start = _sessionStartIndex.clamp(0, _logs.length);
    final session = _logs.sublist(start);
    final body = session.isEmpty ? _logs : session;
    return [
      'Bettbox Enhanced 诊断报告',
      '软件版本: $version',
      '报告时间: ${DateTime.now()}',
      '非App进程开关: ${_enabled ? '开' : '关'}，分身已检测: ${_cloneDetected ? '是' : '否'}',
      '最近分身计划 uid: ${_lastCloneUids.join(', ')}',
      '----------------------------------------',
      if (body.isEmpty) '（暂无日志）' else body.join('\n'),
    ].join('\n');
  }

  /// Runs the native diagnostic snapshot (full ip rule tables,
  /// per-uid route checks, DNS, firewall) into the log.
  static Future<RootRouteResult> runDiagnose() async {
    logSection('手动诊断');
    final res = await service?.rootDiagnose(_lastCloneUids);
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'diagnose unavailable');
    log('诊断${result.ok ? '完成' : '失败'}:\n${result.message}');
    return result;
  }

  // -------------------------------------------------------------- actions

  /// Asks for root (KernelSU/Magisk prompt may appear). Only call
  /// when the user starts the proxy with the toggle on.
  static Future<RootRouteResult> checkRoot() async {
    log('启动检测 root…');
    final res = await service?.rootCheck();
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'root check unavailable');
    log('root 检测${result.ok ? '通过' : '失败'}: ${result.message}');
    return result;
  }

  /// Adds the root routing rule into the running VPN TUN.
  static Future<RootRouteResult> startRoute() async {
    log('VPN 已启动，添加非App进程路由规则…');
    final res = await service?.rootVpnRouteStart();
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'root route unavailable');
    log('添加路由${result.ok ? '成功' : '失败'}:\n${result.message}');
    return result;
  }

  /// On app open: if the app was killed without a normal stop, the
  /// kernel rule outlives the TUN. Remove that stale rule; keep it
  /// while the VPN is still running.
  static Future<void> cleanupStaleRoute() async {
    if (!enabledCached && !_cloneDetected) return;
    final res = await service?.rootVpnRouteCleanupStale();
    if (res != null) {
      log('[残留清理] ${res.ok ? '完成' : '失败'}:\n${res.message}');
    }
  }

  /// Removes the root routing rule.
  static Future<RootRouteResult> stopRoute() async {
    log('移除非App进程路由规则…');
    final res = await service?.rootVpnRouteStop();
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'root route unavailable');
    log('移除路由${result.ok ? '成功' : '失败'}: ${result.message}');
    return result;
  }
  // ---------------------------------------------------------- clone apps

  /// ColorOS app clones run as Android user 999 (sometimes 10), so
  /// the main user's VpnService access control cannot capture them.
  /// Clone entries are stored in the access-control lists as
  /// "userId:packageName" (main entries stay plain package names)
  /// and routed into the VPN by root uid rules, like non-app uids.
  static bool get cloneDetected => system.isAndroid && _cloneDetected;

  static bool isCloneKey(String entry) =>
      RegExp(r'^\d+:.+').hasMatch(entry);

  /// Whether starting the VPN needs root clone routing: checked
  /// clone entries in whitelist mode, or any detected clone when
  /// access control is off (global, like main apps) or in
  /// blacklist mode (all clones except checked ones).
  static bool cloneRouteNeeded({
    required bool accessEnable,
    required bool acceptMode,
    required List<String> currentList,
  }) {
    if (!system.isAndroid) return false;
    if (accessEnable && acceptMode) {
      return currentList.any(isCloneKey);
    }
    return _cloneDetected;
  }

  /// Enumerates clone apps via root. Without root this fails and
  /// callers degrade to main apps only.
  static Future<List<CloneApp>?> enumerateClones() async {
    final res = await service?.rootClonePackages();
    if (res == null || !res.ok) {
      log('[分身] 枚举分身应用失败（需要 root 授权）: ${res?.message ?? 'unavailable'}');
      return null;
    }
    final clones = <CloneApp>[];
    for (final line in res.message.split('\n')) {
      final parts = line.trim().split(' ');
      if (parts.length != 3) continue;
      final userId = int.tryParse(parts[0]);
      final uid = int.tryParse(parts[2]);
      // Skip system-uid entries; only real clone apps (appId >= 10000).
      if (userId == null || uid == null || uid % 100000 < 10000) continue;
      clones.add(
        CloneApp(userId: userId, packageName: parts[1], uid: uid),
      );
    }
    if (clones.length < _cloneCache.length) {
      // Partial enumeration (boot: clone user 999 not ready yet,
      // pm list returns a subset). Never shrink the cache with it:
      // that dropped checked clones from the plan and autostart
      // clone traffic had no network until a manual restart.
      final missing = _cloneCache
          .where((c) => !clones.any((e) => e.key == c.key))
          .map((c) => c.key)
          .join(', ');
      log(
        '[分身] 枚举不完整: 本次 ${clones.length} 个 < 缓存 ${_cloneCache.length} 个'
        '（分身用户可能未就绪），保留缓存合并，缺失: $missing',
      );
      final merged = mergeCloneApps(_cloneCache, clones);
      clones
        ..clear()
        ..addAll(merged);
    }
    _cloneCache = clones;
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setStringList(_cloneCacheKey, [
      for (final clone in clones) clone.cacheLine,
    ]);
    if (clones.isNotEmpty && !_cloneDetected) {
      _cloneDetected = true;
      await prefs?.setBool(_cloneDetectedKey, true);
    }
    log('[分身] 检测到 ${clones.length} 个分身应用:');
    for (final clone in clones) {
      log('[分身]   ${clone.key} uid=${clone.uid}');
    }
    return clones;
  }

  /// Enumerates until the result looks complete: every required
  /// clone key present and no fewer clones than the cache had.
  /// At boot the clone user starts late, so autostart retries for
  /// up to [timeout] instead of planning with a partial list.
  /// A complete first enumeration returns immediately (manual
  /// start is not delayed).
  static Future<List<CloneApp>> enumerateClonesReady({
    Set<String> requiredKeys = const {},
    Duration timeout = const Duration(seconds: 60),
  }) async {
    await load();
    final knownCount = _cloneCache.length;
    final deadline = DateTime.now().add(timeout);
    var attempt = 0;
    while (true) {
      attempt++;
      final clones = await enumerateClones();
      final keys = _cloneCache.map((c) => c.key).toSet();
      final missing = requiredKeys.difference(keys);
      final complete =
          clones != null && missing.isEmpty && _cloneCache.length >= knownCount;
      if (complete) {
        if (attempt > 1) {
          log('[分身] 第 $attempt 次枚举完整: ${_cloneCache.length} 个分身应用');
        }
        return _cloneCache;
      }
      if (DateTime.now().isAfter(deadline)) {
        log(
          '[分身] 枚举重试超时(${timeout.inSeconds}s, $attempt 次)，'
          '按现有缓存 ${_cloneCache.length} 个继续'
          '${missing.isEmpty ? '' : '，仍缺失: ${missing.join(', ')}'}',
        );
        return _cloneCache;
      }
      log(
        '[分身] 枚举未完整(第 $attempt 次, 缓存 ${_cloneCache.length} 个'
        '${missing.isEmpty ? '' : ', 缺失 ${missing.join(', ')}'})，'
        '5 秒后重试（等待分身用户就绪）…',
      );
      await Future.delayed(const Duration(seconds: 5));
    }
  }

  /// Adds root uid routes for the clone apps that should be
  /// proxied under the current access-control mode. Access control
  /// off = global, so all clones are proxied like main apps.
  static Future<RootRouteResult> startCloneRoute({
    required bool accessEnable,
    required bool acceptMode,
    required List<String> currentList,
  }) async {
    final checked = currentList.where(isCloneKey).toSet();
    final clones = await enumerateClonesReady(requiredKeys: checked);
    if (clones.isEmpty && checked.isNotEmpty) {
      return const RootRouteResult(
        ok: false,
        message: 'clone enumeration failed, root required',
      );
    }
    final desired = clones.where((clone) {
      if (!accessEnable) return true;
      return acceptMode
          ? checked.contains(clone.key)
          : !checked.contains(clone.key);
    }).toList();
    _lastCloneUids = desired.map((e) => e.uid).toList();
    await _persistColdStartPlan(cloneUids: _lastCloneUids);
    logSection('分身路由计划');
    log(
      '[分身] 访问控制${accessEnable ? (acceptMode ? '白名单' : '黑名单') : '未开启（全局）'}，'
      '当前名单(${currentList.length}): ${currentList.join(', ')}',
    );
    log(
      '[分身] 勾选分身(${checked.length}): ${checked.join(', ')}',
    );
    log(
      '[分身] 代理 ${desired.length}/${clones.length} 个分身应用: '
      '${desired.map((e) => '${e.key} uid=${e.uid}').join(', ')}',
    );
    final excluded = clones.where((c) => !desired.contains(c)).toList();
    if (excluded.isNotEmpty) {
      log(
        '[分身] 不代理: ${excluded.map((e) => '${e.key} uid=${e.uid}').join(', ')}',
      );
    }
    if (desired.isEmpty) {
      log('[分身] 无需添加 uid 路由');
      _scheduleCloneRecheck(accessEnable, acceptMode, currentList);
      return const RootRouteResult(ok: true, message: 'no clone apps to proxy');
    }
    log('[分身] 添加 uid 路由…');
    final res = await service?.rootCloneRouteStart(
      desired.map((e) => e.uid).toList(),
    );
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'clone route unavailable');
    log('[分身] 添加路由${result.ok ? '成功' : '失败'}:\n${result.message}');
    if (result.ok) {
      _scheduleCloneRecheck(accessEnable, acceptMode, currentList);
    }
    return result;
  }

  static int _cloneRecheckGeneration = 0;

  /// Boot autostart can start before the clone user is ready.
  /// Recheck twice after start and top up any clone uids that only
  /// appear later, so no manual off/on is needed.
  static void _scheduleCloneRecheck(
    bool accessEnable,
    bool acceptMode,
    List<String> currentList,
  ) {
    final generation = ++_cloneRecheckGeneration;
    for (final delay in const [Duration(seconds: 45), Duration(seconds: 120)]) {
      unawaited(
        Future.delayed(delay, () async {
          if (generation != _cloneRecheckGeneration) return;
          final before = _lastCloneUids.toSet();
          final clones = await enumerateClones();
          if (clones == null || generation != _cloneRecheckGeneration) return;
          final checked = currentList.where(isCloneKey).toSet();
          final desired = clones.where((clone) {
            if (!accessEnable) return true;
            return acceptMode
                ? checked.contains(clone.key)
                : !checked.contains(clone.key);
          }).toList();
          final desiredUids = desired.map((e) => e.uid).toSet();
          if (desiredUids.length == before.length &&
              desiredUids.containsAll(before)) {
            log('[分身] 启动后复查(${delay.inSeconds}s): 分身计划无变化(${desired.length} 个)');
            return;
          }
          log(
            '[分身] 启动后复查(${delay.inSeconds}s): 分身计划变化 '
            '$before -> $desiredUids，补齐路由…',
          );
          _lastCloneUids = desiredUids.toList();
          await _persistColdStartPlan(cloneUids: _lastCloneUids);
          if (desiredUids.isEmpty) return;
          final res = await service?.rootCloneRouteStart(_lastCloneUids);
          log(
            '[分身] 复查补齐路由${res?.ok == true ? '成功' : '失败'}:\n${res?.message ?? 'unavailable'}',
          );
        }),
      );
    }
  }

  /// Android 17 blocks cross-profile loopback, so a clone covered
  /// by the VPN cannot reach the VPN HTTP proxy at 127.0.0.1 and
  /// reports no network. When that applies the caller must skip
  /// setHttpProxy and keep clone traffic on the TUN path.
  ///
  /// The clone cache is refreshed here on the start path (root is
  /// already granted when clones were detected before, a clone
  /// entry is checked, or the non-app toggle is on) so an empty
  /// cache does not silently disable the fix. When enumeration is
  /// not possible the reason is logged, never silent.
  static Future<bool> shouldSkipSystemProxyForClones({
    required bool accessEnable,
    required bool acceptMode,
    required List<String> acceptList,
    required List<String> rejectList,
  }) async {
    if (!system.isAndroid) return false;
    final sdkInt = await system.version;
    if (sdkInt < 37) return false;
    await load();
    final mayEnumerate =
        _cloneDetected ||
        _enabled ||
        acceptList.any(isCloneKey) ||
        rejectList.any(isCloneKey);
    if (mayEnumerate) {
      await enumerateClonesReady(
        requiredKeys: {
          ...acceptList.where(isCloneKey),
          ...rejectList.where(isCloneKey),
        },
      );
    } else if (_cloneCache.isEmpty) {
      log(
        '[分身] 分身缓存为空且未检测到分身标记，无法确认分身是否被 VPN 覆盖，'
        '本次保留系统代理；如有分身软件，请先打开访问控制页授权 root 枚举一次',
      );
    }
    final covered = clonesCoveredByVpn(
      accessEnable: accessEnable,
      acceptMode: acceptMode,
      acceptList: acceptList,
      rejectList: rejectList,
      clones: _cloneCache,
    );
    log(
      '[分身] 系统代理决定: ${covered ? '跳过（走 TUN）' : '保留'}；'
      '依据: 访问控制${accessEnable ? (acceptMode ? '白名单' : '黑名单') : '未开启（全局）'}，'
      '分身缓存 ${_cloneCache.length} 个'
      '(${_cloneCache.map((c) => c.key).join(', ')})，'
      '勾选分身 ${acceptList.where(isCloneKey).join(', ')}',
    );
    await _persistColdStartPlan(skipSystemProxy: covered);
    return covered;
  }

  static Future<RootRouteResult> stopCloneRoute() async {
    _cloneRecheckGeneration++;
    log('[分身] 移除分身 uid 路由规则…');
    final res = await service?.rootCloneRouteStop();
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'clone route unavailable');
    log('[分身] 移除路由${result.ok ? '成功' : '失败'}: ${result.message}');
    return result;
  }
}

class RootRouteResult {
  final bool ok;
  final String message;

  const RootRouteResult({required this.ok, required this.message});

  factory RootRouteResult.fromMap(Map<dynamic, dynamic>? map) {
    if (map == null) {
      return const RootRouteResult(ok: false, message: 'no result');
    }
    return RootRouteResult(
      ok: map['ok'] == true,
      message: map['message']?.toString() ?? '',
    );
  }
}

/// Root boot autostart (Android only, Bettbox Enhanced).
///
/// Installs a service.d script (KernelSU/Magisk/APatch) that starts
/// the app at boot with root priority, replacing the normal
/// BOOT_COMPLETED auto-launch. The two toggles are mutually
/// exclusive; enabling one turns the other off. Enabling checks
/// root first and reminds the user to grant it.
class RootAutoLaunch {
  RootAutoLaunch._();

  static const _enabledKey = 'root_auto_launch_enabled';
  static bool _enabled = false;

  static bool get enabledCached => system.isAndroid && _enabled;

  static Future<bool> get enabled async {
    await load();
    return enabledCached;
  }

  static Future<void> load() async {
    if (!system.isAndroid) return;
    final prefs = await preferences.sharedPreferencesCompleter.future;
    _enabled = prefs?.getBool(_enabledKey) ?? false;
  }

  /// Installs/removes the service.d script. Returns the result;
  /// the persisted toggle only changes on success.
  static Future<RootRouteResult> setEnabled(bool value) async {
    RootVpnRoute.log('[Root自启动] ${value ? '开启，检测 root 并安装脚本…' : '关闭，移除脚本…'}');
    if (value) {
      final root = await RootVpnRoute.checkRoot();
      if (!root.ok) {
        RootVpnRoute.log('[Root自启动] 没有 root，未开启');
        return root;
      }
    }
    final res = await service?.rootAutoLaunchSet(value);
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'root autostart unavailable');
    RootVpnRoute.log(
      '[Root自启动] ${value ? '安装' : '移除'}${result.ok ? '成功' : '失败'}:\n${result.message}',
    );
    if (result.ok) {
      _enabled = value;
      final prefs = await preferences.sharedPreferencesCompleter.future;
      await prefs?.setBool(_enabledKey, value);
    }
    return result;
  }
}
