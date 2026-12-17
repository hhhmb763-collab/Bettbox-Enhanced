import 'package:bett_box/common/preferences.dart';
import 'package:bett_box/common/system.dart';
import 'package:bett_box/plugins/service.dart';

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
class RootVpnRoute {
  RootVpnRoute._();

  static const _enabledKey = 'root_non_app_vpn_route_enabled';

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

  static Future<void> setEnabled(bool value) async {
    _enabled = value;
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setBool(_enabledKey, value);
  }

  /// Asks for root (KernelSU/Magisk prompt may appear). Only call
  /// when the user starts the proxy with the toggle on.
  static Future<RootRouteResult> checkRoot() async {
    final res = await service?.rootCheck();
    return res ??
        const RootRouteResult(ok: false, message: 'root check unavailable');
  }

  /// Adds the root routing rule into the running VPN TUN.
  static Future<RootRouteResult> startRoute() async {
    final res = await service?.rootVpnRouteStart();
    return res ??
        const RootRouteResult(ok: false, message: 'root route unavailable');
  }

  /// Removes the root routing rule.
  static Future<RootRouteResult> stopRoute() async {
    final res = await service?.rootVpnRouteStop();
    return res ??
        const RootRouteResult(ok: false, message: 'root route unavailable');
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
