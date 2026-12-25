/// ColorOS clone apps (Android user 999, sometimes 10), pure logic
/// kept separate from the root/service plumbing so it is unit
/// testable. Clone entries are stored in the access-control lists
/// as "userId:packageName"; main entries stay plain package names.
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

  String get cacheLine => '$userId $packageName $uid';

  static CloneApp? parseCache(String line) {
    final parts = line.trim().split(' ');
    if (parts.length != 3) return null;
    final userId = int.tryParse(parts[0]);
    final uid = int.tryParse(parts[2]);
    if (userId == null || uid == null || parts[1].isEmpty) return null;
    return CloneApp(userId: userId, packageName: parts[1], uid: uid);
  }

  @override
  bool operator ==(Object other) =>
      other is CloneApp &&
      other.userId == userId &&
      other.packageName == packageName &&
      other.uid == uid;

  @override
  int get hashCode => Object.hash(userId, packageName, uid);
}

/// Union of the persisted cache and a fresh enumeration. At boot
/// the clone user (999) may not be ready yet and `pm list` returns
/// only a subset (e.g. WebView); replacing the cache with that
/// subset drops checked clones from the routing plan until the
/// user manually restarts. Merging keeps known clone uids (they
/// are stable) so the plan stays complete.
List<CloneApp> mergeCloneApps(
  List<CloneApp> existing,
  List<CloneApp> enumerated,
) {
  final byKey = {for (final app in existing) app.key: app};
  for (final app in enumerated) {
    byKey[app.key] = app;
  }
  return byKey.values.toList();
}

/// Whether any clone app is covered by the VPN under the current
/// access-control mode. Android resolves an allowed main package to
/// every user, so a clone whose main package is allowed (or not
/// rejected) is inside the VPN uid set even without a clone entry.
/// Blacklist granularity therefore follows the main package, same
/// as the system: rejecting only the "999:" entry does not remove
/// the clone from the VPN.
bool clonesCoveredByVpn({
  required bool accessEnable,
  required bool acceptMode,
  required List<String> acceptList,
  required List<String> rejectList,
  required List<CloneApp> clones,
}) {
  if (accessEnable &&
      acceptMode &&
      acceptList.any((entry) => RegExp(r'^\d+:.+').hasMatch(entry))) {
    // A checked clone entry in whitelist mode means the user wants
    // that clone proxied; skip the loopback proxy even when
    // enumeration has not confirmed the clone yet (boot, user 999
    // not ready). A stale entry must not affect global mode.
    return true;
  }
  if (clones.isEmpty) return false;
  if (!accessEnable) return true;
  if (acceptMode) {
    return clones.any(
      (app) =>
          acceptList.contains(app.packageName) ||
          acceptList.contains(app.key),
    );
  }
  return clones.any((app) => !rejectList.contains(app.packageName));
}
