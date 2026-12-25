import 'dart:async';
import 'dart:convert';

import 'package:bett_box/common/system.dart';
import 'package:bett_box/enum/enum.dart';
import 'package:flutter/services.dart';

import '../clash/lib.dart';
import 'root_vpn_route.dart';

typedef NativeEventCallback = Future<void> Function(
  String method,
  dynamic arguments,
);

class Service {
  static final Service _instance = Service._internal();
  final MethodChannel methodChannel = const MethodChannel('service');

  final List<NativeEventCallback> _nativeEventCallbacks = [];

  Service._internal() {
    methodChannel.setMethodCallHandler(_handleMethodCall);
  }

  factory Service() => _instance;

  Future<dynamic> _handleMethodCall(MethodCall call) async {
    for (final callback in _nativeEventCallbacks) {
      await callback(call.method, call.arguments);
    }
  }

  void addNativeEventCallback(NativeEventCallback callback) {
    _nativeEventCallbacks.add(callback);
  }

  void removeNativeEventCallback(NativeEventCallback callback) {
    _nativeEventCallbacks.remove(callback);
  }

  Future<bool?> requestNotificationsPermission() =>
      methodChannel.invokeMethod<bool>('requestNotificationsPermission');

  Future<bool?> syncColdStart(
    String data, {
    String? scriptProfile,
    String? scriptPath,
  }) {
    return methodChannel.invokeMethod<bool>('syncColdStart', {
      'data': data,
      'scriptProfile': scriptProfile,
      'scriptPath': scriptPath,
    });
  }

  Future<bool?> coldStartReady() =>
      methodChannel.invokeMethod<bool>('coldStartReady');

  Future<bool?> startVpn() async {
    var options = await clashLib?.getAndroidVpnOptions();
    if (options != null && options.systemProxy && options.port > 0) {
      // Android 17 blocks cross-profile loopback: a clone covered
      // by the VPN cannot reach the 127.0.0.1 HTTP proxy, so skip
      // setHttpProxy and keep its traffic on the TUN path.
      final accessControl = options.accessControl;
      final skip = await RootVpnRoute.shouldSkipSystemProxyForClones(
        accessEnable: accessControl?.enable ?? false,
        acceptMode:
            accessControl?.mode == AccessControlMode.acceptSelected,
        acceptList: accessControl?.acceptList ?? const [],
        rejectList: accessControl?.rejectList ?? const [],
      );
      if (skip) {
        options = options.copyWith(systemProxy: false);
      }
    }
    return await methodChannel.invokeMethod<bool>('startVpn', {
      'data': json.encode(options),
    });
  }

  Future<bool?> stopVpn() => methodChannel.invokeMethod<bool>('stopVpn');

  Future<RootRouteResult> rootCheck() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootCheck',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootVpnRouteStart() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootVpnRouteStart',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootAutoLaunchSet(bool enabled) async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootAutoLaunchSet',
      {'enabled': enabled},
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootVpnRouteStop() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootVpnRouteStop',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootClonePackages() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootClonePackages',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootCloneRouteStart(List<int> uids) async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootCloneRouteStart',
      {'uids': uids},
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootCloneRouteStop() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootCloneRouteStop',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootDiagnose(List<int> uids) async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootDiagnose',
      {'uids': uids},
    );
    return RootRouteResult.fromMap(res);
  }

  Future<RootRouteResult> rootVpnRouteCleanupStale() async {
    final res = await methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'rootVpnRouteCleanupStale',
    );
    return RootRouteResult.fromMap(res);
  }

  Future<bool> isSmartStopped() async {
    return await methodChannel.invokeMethod<bool>('isSmartStopped') ?? false;
  }

  Future<void> requestSmartAutoStopCheck() =>
      methodChannel.invokeMethod<bool>('requestSmartAutoStopCheck');

  Future<String?> getCurrentDns() =>
      methodChannel.invokeMethod<String>('getCurrentDns');

  Future<bool> getStatus() async {
    return await methodChannel.invokeMethod<bool>('status') ?? false;
  }

  String? _speedNotificationProfile;

  bool needsSpeedNotificationSync(String profileName) =>
      _speedNotificationProfile != profileName;

  Future<void> updateNotificationSpeed(
    String profileName,
    String speedInfo,
  ) async {
    await methodChannel.invokeMethod<void>('updateNotificationSpeed', {
      'profileName': profileName,
      'speedInfo': speedInfo,
    });
    _speedNotificationProfile = profileName;
  }

  Future<void> restoreNotification() async {
    _speedNotificationProfile = null;
    await methodChannel.invokeMethod<void>('restoreNotification');
  }

  Future<bool?> setHighPriorityNotification(bool enabled) async {
    return await methodChannel.invokeMethod<bool>(
      'setHighPriorityNotification',
      {'enabled': enabled},
    );
  }
}

Service? get service => system.isAndroid ? Service() : null;
