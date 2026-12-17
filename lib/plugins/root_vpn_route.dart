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
    if (!enabledCached) return;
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
