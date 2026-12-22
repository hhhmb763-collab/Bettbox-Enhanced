import 'dart:convert';
import 'dart:typed_data';

import 'package:bett_box/common/common.dart';
import 'package:bett_box/common/network_matcher.dart';
import 'package:bett_box/enum/enum.dart';
import 'package:bett_box/plugins/app.dart';
import 'package:bett_box/plugins/root_vpn_route.dart';
import 'package:bett_box/plugins/service.dart';
import 'package:bett_box/providers/providers.dart';
import 'package:bett_box/state.dart';
import 'package:bett_box/widgets/widgets.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

/// Non-app processes via VPN toggle (Android only, Bettbox Enhanced).
/// Off: upstream behaviour, root is never checked.
/// On: starting checks root first and reminds the user to grant it;
/// the original VPN starts as usual and root routes non-app uids
/// (e.g. a chroot Ubuntu) into the same VPN TUN.
class RootVpnRouteItem extends StatefulWidget {
  const RootVpnRouteItem({super.key});

  @override
  State<RootVpnRouteItem> createState() => _RootVpnRouteItemState();
}

class _RootVpnRouteItemState extends State<RootVpnRouteItem> {
  bool _enabled = RootVpnRoute.enabledCached;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    RootVpnRoute.enabled.then((value) {
      if (mounted && value != _enabled) setState(() => _enabled = value);
    });
  }

  Future<void> _setEnabled(bool value) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      // Toggling while running would leave the root route pointing
      // at a VPN that is about to change, so stop first.
      if (globalState.isStart) {
        await globalState.appController.updateStatus(false);
      }
      await RootVpnRoute.setEnabled(value);
      if (mounted) setState(() => _enabled = value);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    return ListItem.switchItem(
      title: Text(zh ? '非App进程走代理（Root）' : 'Non-app processes via VPN (Root)'),
      subtitle: Text(
        zh
            ? '保留原 VPN。用 root 把 chroot Ubuntu 等非 App 进程的流量也路由进 VPN，解决它们用不了代理的问题。点启动时会检测 root，没授权会提醒你去 KernelSU / Magisk 开启。不开启则完全走原来的 VPN，不检测 root。请关闭系统「私人 DNS」。'
            : 'Keeps the original VPN. Root routes non-app processes such as a chroot Ubuntu into the VPN too. Starting checks root and reminds you to grant it in KernelSU / Magisk. Off means plain upstream VPN with no root check. Turn off system Private DNS.',
      ),
      delegate: SwitchDelegate(
        value: _enabled,
        onChanged: _busy ? (_) {} : _setEnabled,
      ),
    );
  }
}

/// Separate log for the non-app-via-VPN feature (not the core log):
/// toggle changes, root check, route add/remove and script output.
/// Copyable and exportable so failures can be diagnosed.
class RootVpnRouteLogItem extends StatelessWidget {
  const RootVpnRouteLogItem({super.key});

  @override
  Widget build(BuildContext context) {
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    return ListItem(
      title: Text(zh ? '非App进程日志' : 'Non-app processes log'),
      subtitle: Text(
        zh
            ? '单独记录这个功能的开关、root 检测和路由添加结果，不和核心日志混在一起，可复制导出排查问题。'
            : 'Separate log for this feature only: toggle, root check and routing results. Copy or export to diagnose.',
      ),
      onTap: () {
        Navigator.of(context).push(
          MaterialPageRoute<void>(
            builder: (_) => const RootVpnRouteLogPage(),
          ),
        );
      },
    );
  }
}

class RootVpnRouteLogPage extends StatelessWidget {
  const RootVpnRouteLogPage({super.key});

  @override
  Widget build(BuildContext context) {
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    return Scaffold(
      appBar: AppBar(
        title: Text(zh ? '非App进程日志' : 'Non-app processes log'),
        actions: [
          IconButton(
            tooltip: zh ? '复制全部' : 'Copy all',
            icon: const Icon(Icons.copy),
            onPressed: () async {
              await Clipboard.setData(
                ClipboardData(text: RootVpnRoute.exportText),
              );
              if (context.mounted) {
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(content: Text(zh ? '日志已复制' : 'Log copied')),
                );
              }
            },
          ),
          IconButton(
            tooltip: zh ? '导出日志' : 'Export log',
            icon: const Icon(Icons.file_download),
            onPressed: () async {
              final now = DateTime.now();
              String two(int v) => v.toString().padLeft(2, '0');
              final name =
                  'bettbox-enhanced-nonapp-log-'
                  '${now.year}${two(now.month)}${two(now.day)}-'
                  '${two(now.hour)}${two(now.minute)}${two(now.second)}.txt';
              await picker.saveFile(
                name,
                Uint8List.fromList(utf8.encode(RootVpnRoute.exportText)),
              );
            },
          ),
          IconButton(
            tooltip: zh ? '清空' : 'Clear',
            icon: const Icon(Icons.delete_outline),
            onPressed: () => RootVpnRoute.clearLogs(),
          ),
        ],
      ),
      body: ValueListenableBuilder<int>(
        valueListenable: RootVpnRoute.logRevision,
        builder: (context, _, _) {
          final logs = RootVpnRoute.logs;
          if (logs.isEmpty) {
            return Center(child: Text(zh ? '暂无日志' : 'No log yet'));
          }
          return ListView.builder(
            padding: const EdgeInsets.all(12),
            itemCount: logs.length,
            itemBuilder: (context, index) => SelectableText(
              logs[index],
              style: const TextStyle(fontSize: 12, fontFamily: 'monospace'),
            ),
          );
        },
      ),
    );
  }
}

class SmartAutoStopSection extends ConsumerWidget {
  const SmartAutoStopSection({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final smartAutoStop = ref.watch(
      vpnSettingProvider.select((state) => state.smartAutoStop),
    );
    final smartAutoStopNetworks = ref.watch(
      vpnSettingProvider.select((state) => state.smartAutoStopNetworks),
    );

    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        ListItem.switchItem(
          title: Text(appLocalizations.smartAutoStop),
          subtitle: Text(appLocalizations.smartAutoStopDesc),
          delegate: SwitchDelegate(
            value: smartAutoStop,
            onChanged: (bool value) async {
              ref
                  .read(vpnSettingProvider.notifier)
                  .updateState((state) => state.copyWith(smartAutoStop: value));
            },
          ),
        ),
        if (smartAutoStop) ...[
          Divider(
            height: 1,
            thickness: 1,
            color: context.colorScheme.outlineVariant.withValues(
              alpha: context.colorScheme.brightness == Brightness.light
                  ? 0.6
                  : 0.45,
            ),
            indent: 16,
            endIndent: 16,
          ),
          ListItem.input(
            title: Text(appLocalizations.networkMatch),
            subtitle: Text(
              smartAutoStopNetworks.isEmpty
                  ? appLocalizations.networkMatchHint
                  : smartAutoStopNetworks,
            ),
            delegate: InputDelegate(
              title: appLocalizations.networkMatch,
              value: smartAutoStopNetworks,
              onChanged: (String? value) {
                if (value != null) {
                  ref
                      .read(vpnSettingProvider.notifier)
                      .updateState(
                        (state) => state.copyWith(smartAutoStopNetworks: value),
                      );
                }
              },
              validator: (String? value) {
                if (value == null || value.isEmpty) return null;
                return NetworkMatcher.getValidationError(
                  value,
                  invalidFormatMsg: appLocalizations.invalidIpFormat,
                  tooManyRulesMsg: appLocalizations.tooManyRules,
                );
              },
            ),
          ),
        ],
      ],
    );
  }
}

class DozeSuspendItem extends ConsumerWidget {
  const DozeSuspendItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final dozeSuspend = ref.watch(
      vpnSettingProvider.select((state) => state.dozeSuspend),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.dozeSuspend),
      subtitle: Text(appLocalizations.dozeSuspendDesc),
      delegate: SwitchDelegate(
        value: dozeSuspend,
        onChanged: (bool value) {
          ref
              .read(vpnSettingProvider.notifier)
              .updateState((state) => state.copyWith(dozeSuspend: value));
        },
      ),
    );
  }
}

class StoreFixItem extends ConsumerWidget {
  const StoreFixItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final storeFix = ref.watch(
      vpnSettingProvider.select((state) => state.storeFix),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.storeFix),
      subtitle: Text(appLocalizations.storeFixDesc),
      delegate: SwitchDelegate(
        value: storeFix,
        onChanged: (bool value) async {
          ref
              .read(vpnSettingProvider.notifier)
              .updateState((state) => state.copyWith(storeFix: value));

          final currentHosts = Map<String, String>.from(
            ref.read(patchClashConfigProvider).hosts,
          );

          if (value) {
            currentHosts['services.googleapis.cn'] = 'services.googleapis.com';
          } else {
            currentHosts.remove('services.googleapis.cn');
          }

          ref
              .read(patchClashConfigProvider.notifier)
              .updateState((state) => state.copyWith(hosts: currentHosts));
        },
      ),
    );
  }
}

class CloseConnectionsItem extends ConsumerWidget {
  const CloseConnectionsItem({super.key});

  @override
  Widget build(BuildContext context, ref) {
    final closeConnections = ref.watch(
      appSettingProvider.select((state) => state.closeConnections),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.autoCloseConnections),
      subtitle: Text(appLocalizations.autoCloseConnectionsDesc),
      delegate: SwitchDelegate(
        value: closeConnections,
        onChanged: (value) async {
          ref
              .read(appSettingProvider.notifier)
              .updateState((state) => state.copyWith(closeConnections: value));
        },
      ),
    );
  }
}

class QuickResponseItem extends ConsumerWidget {
  const QuickResponseItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final quickResponse = ref.watch(
      vpnSettingProvider.select((state) => state.quickResponse),
    );

    return ListItem.switchItem(
      title: Text(appLocalizations.quickResponse),
      subtitle: Text(appLocalizations.quickResponseDesc),
      delegate: SwitchDelegate(
        value: quickResponse,
        onChanged: (bool value) {
          ref
              .read(vpnSettingProvider.notifier)
              .updateState((state) => state.copyWith(quickResponse: value));
        },
      ),
    );
  }
}

class NetworkFixItem extends ConsumerWidget {
  const NetworkFixItem({super.key});

  bool _applyNetworkFix(bool enable) {
    const regPath =
        r'HKEY_LOCAL_MACHINE\SYSTEM\CurrentControlSet\Services\NlaSvc\Parameters\Internet';
    final (content, host, hostV6, path) = enable
        ? ('""', 'dns.alidns.com', 'dns.alidns.com', 'dns-query')
        : (
            '"Microsoft NCSI"',
            'www.msftncsi.com',
            'ipv6.msftncsi.com',
            'ncsi.txt',
          );
    final values = [
      ('ActiveDnsProbeContent', 'REG_SZ', '"131.107.255.255"'),
      ('ActiveDnsProbeContentV6', 'REG_SZ', '"fd3e:4f5a:5b81::1"'),
      ('ActiveDnsProbeHost', 'REG_SZ', '"dns.msftncsi.com"'),
      ('ActiveDnsProbeHostV6', 'REG_SZ', '"dns.msftncsi.com"'),
      ('ActiveWebProbeContent', 'REG_SZ', content),
      ('ActiveWebProbeContentV6', 'REG_SZ', content),
      ('ActiveWebProbeHost', 'REG_SZ', '"$host"'),
      ('ActiveWebProbeHostV6', 'REG_SZ', '"$hostV6"'),
      ('ActiveWebProbePath', 'REG_SZ', '"$path"'),
      ('ActiveWebProbePathV6', 'REG_SZ', '"$path"'),
      ('CaptivePortalTimer', 'REG_DWORD', '0x00000000'),
      (
        'CaptivePortalTimerBackOffIncrementsInSeconds',
        'REG_DWORD',
        '0x00000001',
      ),
      ('CaptivePortalTimerMaxInSeconds', 'REG_DWORD', '0x0000001e'),
      ('EnableActiveProbing', 'REG_DWORD', '0x00000001'),
      ('PassivePollPeriod', 'REG_DWORD', '0x0000000f'),
      ('StaleThreshold', 'REG_DWORD', '0x0000001e'),
      ('WebTimeout', 'REG_DWORD', '0x00000023'),
    ];
    final command = values
        .map((v) => 'reg add "$regPath" /v ${v.$1} /t ${v.$2} /d ${v.$3} /f')
        .join(' && ');
    return windows?.runas('cmd.exe', '/c $command') ?? false;
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final networkFix = ref.watch(
      vpnSettingProvider.select((state) => state.networkFix),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.networkFix),
      subtitle: Text(appLocalizations.networkFixDesc),
      delegate: SwitchDelegate(
        value: networkFix,
        onChanged: (bool value) {
          if (!_applyNetworkFix(value)) return;
          ref
              .read(vpnSettingProvider.notifier)
              .updateState((state) => state.copyWith(networkFix: value));
        },
      ),
    );
  }
}

class HighPriorityItem extends ConsumerWidget {
  const HighPriorityItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final enableHighPriority = ref.watch(
      appSettingProvider.select((state) => state.enableHighPriority),
    );

    return ListItem.switchItem(
      title: Text(appLocalizations.highPriority),
      subtitle: Text(appLocalizations.highPriorityDesc),
      delegate: SwitchDelegate(
        value: enableHighPriority,
        onChanged: (bool value) async {
          ref
              .read(appSettingProvider.notifier)
              .updateState(
                (state) => state.copyWith(enableHighPriority: value),
              );

          if (system.isWindows) {
            await globalState.appController.safeRun(
              () => globalState.appController.setProcessPriority(value),
            );
          }
        },
      ),
    );
  }
}

class BatteryOptimizationItem extends StatelessWidget {
  final VoidCallback onRequest;

  const BatteryOptimizationItem({super.key, required this.onRequest});

  @override
  Widget build(BuildContext context) {
    return ListItem.switchItem(
      title: Text(appLocalizations.batteryOptimization),
      subtitle: Text(appLocalizations.batteryOptimizationDesc),
      delegate: SwitchDelegate(value: false, onChanged: (_) => onRequest()),
    );
  }
}

class LoopbackProtectionItem extends ConsumerWidget {
  const LoopbackProtectionItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final loopbackProtection = ref.watch(
      vpnSettingProvider.select((state) => state.loopbackProtection),
    );

    return ListItem.switchItem(
      title: Text(appLocalizations.loopbackProtection),
      subtitle: Text(appLocalizations.loopbackProtectionDesc),
      delegate: SwitchDelegate(
        value: loopbackProtection,
        onChanged: (bool value) {
          ref
              .read(vpnSettingProvider.notifier)
              .updateState(
                (state) => state.copyWith(loopbackProtection: value),
              );
        },
      ),
    );
  }
}

class DisableQuicSection extends ConsumerWidget {
  const DisableQuicSection({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final (:disableQuic, :disableQuicBypassDirect) = ref.watch(
      vpnSettingProvider.select(
        (state) => (
          disableQuic: state.disableQuic,
          disableQuicBypassDirect: state.disableQuicBypassDirect,
        ),
      ),
    );

    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        ListItem.switchItem(
          title: Text(appLocalizations.disableQuic),
          subtitle: Text(appLocalizations.disableQuicDesc),
          delegate: SwitchDelegate(
            value: disableQuic,
            onChanged: (bool value) {
              ref
                  .read(vpnSettingProvider.notifier)
                  .updateState((state) => state.copyWith(disableQuic: value));
            },
          ),
        ),
        if (disableQuic) ...[
          Divider(
            height: 1,
            thickness: 1,
            color: context.colorScheme.outlineVariant.withValues(
              alpha: context.colorScheme.brightness == Brightness.light
                  ? 0.6
                  : 0.45,
            ),
            indent: 16,
            endIndent: 16,
          ),
          ListItem.switchItem(
            title: Text(appLocalizations.disableQuicBypassDirect),
            subtitle: Text(appLocalizations.disableQuicBypassDirectDesc),
            delegate: SwitchDelegate(
              value: disableQuicBypassDirect,
              onChanged: (bool value) {
                ref
                    .read(vpnSettingProvider.notifier)
                    .updateState(
                      (state) => state.copyWith(disableQuicBypassDirect: value),
                    );
              },
            ),
          ),
        ],
      ],
    );
  }
}

class HighPriorityNotificationItem extends ConsumerWidget {
  const HighPriorityNotificationItem({super.key});

  Future<bool> _showConfirmDialog(BuildContext context) async {
    final result = await globalState.showCommonDialog<bool>(
      child: CommonDialog(
        title: appLocalizations.notificationHighPriority,
        actions: [
          TextButton(
            onPressed: () {
              Navigator.of(context, rootNavigator: true).pop(false);
            },
            child: Text(appLocalizations.cancel),
          ),
          TextButton(
            onPressed: () {
              Navigator.of(context, rootNavigator: true).pop(true);
            },
            child: Text(appLocalizations.confirm),
          ),
        ],
        child: Text(appLocalizations.notificationHighPriorityTip),
      ),
    );
    return result == true;
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final highPriority = ref.watch(
      vpnSettingProvider.select((state) => state.highPriorityNotification),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.notificationHighPriority),
      subtitle: Text(appLocalizations.notificationHighPriorityDesc),
      delegate: SwitchDelegate(
        value: highPriority,
        onChanged: (bool value) async {
          if (value) {
            final confirm = await _showConfirmDialog(context);
            if (!confirm) return;
          }
          ref
              .read(vpnSettingProvider.notifier)
              .updateState(
                (state) => state.copyWith(highPriorityNotification: value),
              );
          if (system.isAndroid) {
            await service?.setHighPriorityNotification(value);
          }
        },
      ),
    );
  }
}

class NetworkSpeedNotificationItem extends ConsumerWidget {
  const NetworkSpeedNotificationItem({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final networkSpeedNotification = ref.watch(
      vpnSettingProvider.select((state) => state.networkSpeedNotification),
    );
    return ListItem.switchItem(
      title: Text(appLocalizations.networkSpeedNotification),
      subtitle: Text(appLocalizations.networkSpeedNotificationDesc),
      delegate: SwitchDelegate(
        value: networkSpeedNotification,
        onChanged: (bool value) async {
          ref
              .read(vpnSettingProvider.notifier)
              .updateState(
                (state) => state.copyWith(networkSpeedNotification: value),
              );
          if (!value && system.isAndroid) {
            await service?.restoreNotification();
          }
        },
      ),
    );
  }
}

class TraySection extends ConsumerWidget {
  const TraySection({super.key});

  Future<void> _showTrayClickBehaviorDialog(
    BuildContext context,
    WidgetRef ref, {
    required TrayClickBehavior leftBehavior,
    required TrayClickBehavior rightBehavior,
  }) async {
    final result = await globalState
        .showCommonDialog<
          ({TrayClickBehavior leftBehavior, TrayClickBehavior rightBehavior})
        >(
          child: _TrayClickBehaviorDialog(
            leftBehavior: leftBehavior,
            rightBehavior: rightBehavior,
          ),
        );
    if (result == null) return;
    ref
        .read(vpnSettingProvider.notifier)
        .updateState(
          (state) => state.copyWith(
            trayLeftClickBehavior: result.leftBehavior,
            trayRightClickBehavior: result.rightBehavior,
          ),
        );
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final (trayEnhancement, leftBehavior, rightBehavior) = ref.watch(
      vpnSettingProvider.select(
        (state) => (
          state.trayEnhancement,
          state.trayLeftClickBehavior,
          state.trayRightClickBehavior,
        ),
      ),
    );
    final enableTraySpeed = ref.watch(
      vpnSettingProvider.select((state) => state.enableTraySpeed),
    );

    final showClickBehaviorSetting = system.isMacOS;

    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        ListItem.switchItem(
          title: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Flexible(child: Text(appLocalizations.trayEnhancement)),
              if (showClickBehaviorSetting) ...[
                TitleSettingButton(
                  tooltip: appLocalizations.trayClickBehavior,
                  onTap: () => _showTrayClickBehaviorDialog(
                    context,
                    ref,
                    leftBehavior: leftBehavior,
                    rightBehavior: rightBehavior,
                  ),
                ),
              ],
            ],
          ),
          subtitle: Text(appLocalizations.trayEnhancementDesc),
          delegate: SwitchDelegate(
            value: trayEnhancement,
            onChanged: (bool value) async {
              ref
                  .read(vpnSettingProvider.notifier)
                  .updateState(
                    (state) => state.copyWith(trayEnhancement: value),
                  );
              await globalState.appController.updateTray();
            },
          ),
        ),
        if (system.isMacOS) ...[
          Divider(
            height: 1,
            thickness: 1,
            color: context.colorScheme.outlineVariant.withValues(
              alpha: context.colorScheme.brightness == Brightness.light
                  ? 0.6
                  : 0.45,
            ),
            indent: 16,
            endIndent: 16,
          ),
          ListItem.switchItem(
            title: Text(appLocalizations.enableTraySpeed),
            subtitle: Text(appLocalizations.enableTraySpeedDesc),
            delegate: SwitchDelegate(
              value: enableTraySpeed,
              onChanged: (bool value) async {
                ref
                    .read(vpnSettingProvider.notifier)
                    .updateState(
                      (state) => state.copyWith(enableTraySpeed: value),
                    );
                await globalState.appController.updateTray();
              },
            ),
          ),
        ],
      ],
    );
  }
}

class _TrayClickBehaviorDialog extends StatefulWidget {
  final TrayClickBehavior leftBehavior;
  final TrayClickBehavior rightBehavior;

  const _TrayClickBehaviorDialog({
    required this.leftBehavior,
    required this.rightBehavior,
  });

  @override
  State<_TrayClickBehaviorDialog> createState() =>
      _TrayClickBehaviorDialogState();
}

class _TrayClickBehaviorDialogState extends State<_TrayClickBehaviorDialog> {
  late TrayClickBehavior _leftBehavior;
  late TrayClickBehavior _rightBehavior;

  @override
  void initState() {
    super.initState();
    _leftBehavior = widget.leftBehavior;
    _rightBehavior = widget.rightBehavior;
  }

  List<SegmentOption<TrayClickBehavior>> get _options => [
    SegmentOption(
      value: TrayClickBehavior.showPanel,
      icon: const AppIcon(Icons.dashboard_outlined),
      label: appLocalizations.showPanel,
    ),
    SegmentOption(
      value: TrayClickBehavior.showMenu,
      icon: const AppIcon(Icons.menu),
      label: appLocalizations.showMenu,
    ),
  ];

  @override
  Widget build(BuildContext context) {
    return CommonDialog(
      title: appLocalizations.trayClickBehavior,
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(appLocalizations.cancel),
        ),
        FilledButton(
          onPressed: () {
            Navigator.of(
              context,
            ).pop((leftBehavior: _leftBehavior, rightBehavior: _rightBehavior));
          },
          child: Text(appLocalizations.confirm),
        ),
      ],
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            appLocalizations.leftClickBehavior,
            style: context.textTheme.titleSmall,
          ),
          const SizedBox(height: 8),
          SegmentButtonGroup<TrayClickBehavior>(
            options: _options,
            selected: _leftBehavior,
            onSelected: (behavior) => setState(() => _leftBehavior = behavior),
          ),
          const SizedBox(height: 20),
          Text(
            appLocalizations.rightClickBehavior,
            style: context.textTheme.titleSmall,
          ),
          const SizedBox(height: 8),
          SegmentButtonGroup<TrayClickBehavior>(
            options: _options,
            selected: _rightBehavior,
            onSelected: (behavior) => setState(() => _rightBehavior = behavior),
          ),
        ],
      ),
    );
  }
}

class OtherSettingView extends StatefulWidget {
  const OtherSettingView({super.key});

  @override
  State<OtherSettingView> createState() => _OtherSettingViewState();
}

class _OtherSettingViewState extends State<OtherSettingView>
    with WidgetsBindingObserver {
  bool _showBatteryOptimization =
      system.isAndroid && app.ignoringBatteryOptimizations == false;
  bool _isWaitingForSettings = false;

  @override
  void initState() {
    super.initState();
    if (!system.isAndroid) return;
    WidgetsBinding.instance.addObserver(this);
    _checkBatteryOptimization();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) return;
    final maxRetries = _isWaitingForSettings ? 3 : 1;
    _isWaitingForSettings = false;
    _checkBatteryOptimization(maxRetries: maxRetries);
  }

  Future<void> _checkBatteryOptimization({int maxRetries = 1}) async {
    for (int attempt = 0; attempt < maxRetries; attempt++) {
      try {
        final isIgnoring = await app.isIgnoringBatteryOptimizations();
        if (!mounted) return;
        if (_showBatteryOptimization == isIgnoring) {
          setState(() => _showBatteryOptimization = !isIgnoring);
        }
        if (isIgnoring || attempt >= maxRetries - 1) return;
        await Future.delayed(const Duration(milliseconds: 666));
      } catch (e) {
        commonPrint.warn('Check battery optimization failed: $e');
        return;
      }
    }
  }

  Future<void> _requestBatteryOptimization() async {
    _isWaitingForSettings = true;
    try {
      await app.requestIgnoreBatteryOptimizations();
    } catch (e) {
      commonPrint.warn('Request battery optimization failed: $e');
      _isWaitingForSettings = false;
    }
  }

  @override
  Widget build(BuildContext context) {
    return generateListView([
      ...generateSection(
        title: appLocalizations.connections,
        items: [
          if (system.isAndroid) const RootVpnRouteItem(),
          if (system.isAndroid) const RootVpnRouteLogItem(),
          const SmartAutoStopSection(),
          if (system.isAndroid) const QuickResponseItem(),
          if (system.isDesktop) const CloseConnectionsItem(),
          const LoopbackProtectionItem(),
          const DisableQuicSection(),
        ],
      ),
      if (system.isAndroid)
        ...generateSection(
          title: appLocalizations.notification,
          items: const [
            HighPriorityNotificationItem(),
            NetworkSpeedNotificationItem(),
          ],
        ),
      ...generateSection(
        title: appLocalizations.system,
        items: [
          if (system.isAndroid) const DozeSuspendItem(),
          if (system.isAndroid) const StoreFixItem(),
          if (!system.isAndroid) const TraySection(),
          if (system.isWindows) const HighPriorityItem(),
          if (system.isWindows) const NetworkFixItem(),
          if (_showBatteryOptimization)
            BatteryOptimizationItem(onRequest: _requestBatteryOptimization),
        ],
      ),
    ]);
  }
}
