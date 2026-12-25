import 'package:bett_box/common/preferences.dart';
import 'package:bett_box/common/system.dart';
import 'package:bett_box/plugins/service.dart';
import 'package:flutter/foundation.dart';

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
  static const _maxLogs = 300;
  static const _cloneDetectedKey = 'clone_apps_detected';
  static bool _cloneDetected = false;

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
    logRevision.value++;
    await _persistLogs();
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
    if (res != null && res.message.contains('stale rule removed')) {
      log('检测到非正常停止残留规则，已自动清理');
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
    if (clones.isNotEmpty && !_cloneDetected) {
      _cloneDetected = true;
      final prefs = await preferences.sharedPreferencesCompleter.future;
      await prefs?.setBool(_cloneDetectedKey, true);
    }
    log('[分身] 检测到 ${clones.length} 个分身应用');
    return clones;
  }

  /// Adds root uid routes for the clone apps that should be
  /// proxied under the current access-control mode. Access control
  /// off = global, so all clones are proxied like main apps.
  static Future<RootRouteResult> startCloneRoute({
    required bool accessEnable,
    required bool acceptMode,
    required List<String> currentList,
  }) async {
    final clones = await enumerateClones();
    if (clones == null) {
      return const RootRouteResult(
        ok: false,
        message: 'clone enumeration failed, root required',
      );
    }
    final checked = currentList.where(isCloneKey).toSet();
    final desired = clones.where((clone) {
      if (!accessEnable) return true;
      return acceptMode
          ? checked.contains(clone.key)
          : !checked.contains(clone.key);
    }).toList();
    log(
      '[分身] 访问控制${accessEnable ? (acceptMode ? '白名单' : '黑名单') : '未开启（全局）'}，'
      '代理 ${desired.length}/${clones.length} 个分身应用，添加 uid 路由…',
    );
    if (desired.isEmpty) {
      return const RootRouteResult(ok: true, message: 'no clone apps to proxy');
    }
    final res = await service?.rootCloneRouteStart(
      desired.map((e) => e.uid).toList(),
    );
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'clone route unavailable');
    log('[分身] 添加路由${result.ok ? '成功' : '失败'}:\n${result.message}');
    return result;
  }

  static Future<RootRouteResult> stopCloneRoute() async {
    log('[分身] 移除分身 uid 路由规则…');
    final res = await service?.rootCloneRouteStop();
    final result =
        res ??
        const RootRouteResult(ok: false, message: 'clone route unavailable');
    log('[分身] 移除路由${result.ok ? '成功' : '失败'}: ${result.message}');
    return result;
  }
}

class CloneApp {
  final int userId;
  final String packageName;
  final int uid;

  const CloneApp({
    required this.userId,
    required this.packageName,
    required this.uid,
  });

  String get key => '$userId:$packageName';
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
    _cloneDetected = prefs?.getBool(_cloneDetectedKey) ?? false;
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
