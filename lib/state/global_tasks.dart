part of '../state.dart';

extension GlobalStateTasks on GlobalState {
  Future<void> startUpdateTasks([UpdateTasks? tasks]) async {
    if (tasks != null) {
      this.tasks = tasks;
    }
    if (backgroundMode.value && !_keepBackgroundTrafficUpdates) {
      stopUpdateTasks();
      return;
    }
    final token = ++_taskLoopToken;
    timer?.cancel();
    timer = null;
    if (_isExecutingTasks) {
      _needsTaskRestart = true;
      return;
    }
    await _runUpdateLoop(token);
  }

  Future<void> _runUpdateLoop(int token) async {
    if (token != _taskLoopToken) return;
    _isExecutingTasks = true;
    try {
      await executorUpdateTask();
    } finally {
      _isExecutingTasks = false;
    }
    if (_needsTaskRestart) {
      _needsTaskRestart = false;
      await _runUpdateLoop(_taskLoopToken);
      return;
    }
    if (token != _taskLoopToken) return;
    timer = Timer(const Duration(seconds: 1), () {
      unawaited(_runUpdateLoop(token));
    });
  }

  Future<void> executorUpdateTask() async {
    for (final task in tasks) {
      try {
        await task();
      } catch (e) {
        commonPrint.warn('Background task failed: $e');
      }
    }
    timer = null;
  }

  void stopUpdateTasks() {
    _taskLoopToken++;
    _needsTaskRestart = false;
    timer?.cancel();
    timer = null;
  }

  Future<void> handleBackground() async {
    if (system.isDesktop) {
      final isMinimized = await window?.isMinimized ?? false;
      final isVisible = await window?.isVisible ?? true;
      if (!isMinimized && isVisible) {
        return;
      }
      animationEnabled.value = false;
    }
    if (!backgroundMode.value) {
      backgroundMode.value = true;
      windows?.setBackgroundMemoryPriority(true);
      _scheduleBackgroundCleanup();
    }
    render?.pause();

    if (!_keepBackgroundTrafficUpdates) {
      stopUpdateTasks();
    }

    dashboardRefreshManager.stop();
  }

  bool get _keepBackgroundTrafficUpdates {
    final vpnProps = appController.ref.read(vpnSettingProvider);
    return system.isMacOS && vpnProps.enableTraySpeed;
  }

  Future<void> handleScreenStateChanged(bool isOn) async {
    isScreenOn = isOn;
    if (!backgroundMode.value) return;
    if (!_keepBackgroundTrafficUpdates) {
      stopUpdateTasks();
      return;
    }
    if (!isStart) return;
    await startUpdateTasks([
      appController.updateRunTime,
      appController.updateTraffic,
    ]);
  }

  void handleForeground() {
    isScreenOn = true;
    if (system.isDesktop) {
      animationEnabled.value = true;
    }
    if (!backgroundMode.value) {
      return;
    }
    backgroundMode.value = false;
    windows?.setBackgroundMemoryPriority(false);
    _backgroundCoreGcTimer?.cancel();
    _backgroundCoreGcTimer = null;
    _backgroundCleanupTimer?.cancel();
    _backgroundCleanupTimer = null;
    syncVpnState();
  }

  Future<void> syncVpnState() async {
    if (!system.isAndroid) return;
    try {
      final actuallyRunning = await service?.getStatus() ?? false;
      if (!actuallyRunning || isStart) return;
      await updateStartTime();
      if (!isStart) return;
      appController.ref.read(runTimeProvider.notifier).value = 0;
      await startUpdateTasks([
        appController.updateRunTime,
        appController.updateTraffic,
      ]);
    } catch (e) {
      commonPrint.warn('Sync VPN state failed: $e');
    }
  }

  Future<void> resumeForegroundUpdates() async {
    dashboardRefreshManager.start();
    if (!isStart) {
      return;
    }

    await appController.updateRunTime();
    await appController.updateTraffic();
    await startUpdateTasks([
      appController.updateRunTime,
      appController.updateTraffic,
    ]);
  }

  void _scheduleBackgroundCleanup() {
    _backgroundCoreGcTimer?.cancel();
    _backgroundCoreGcTimer = Timer(const Duration(seconds: 30), () {
      _backgroundCoreGcTimer = null;
      if (!backgroundMode.value) {
        return;
      }
      unawaited(_checkAndRunBackgroundCoreGc());
    });

    _backgroundCleanupTimer?.cancel();
    _backgroundCleanupTimer = Timer(
      Duration(seconds: system.isAndroid ? 180 : 300),
      () {
        _backgroundCleanupTimer = null;
        if (!backgroundMode.value) {
          return;
        }
        cleanupBackgroundResources();
      },
    );
  }

  Future<void> _checkAndRunBackgroundCoreGc() async {
    if (!backgroundMode.value || !isInit) {
      return;
    }
    try {
      await clashCore.requestGc(
        forceFreeOSMemory: true,
        purge: !system.isWindows,
      );
    } catch (e) {
      commonPrint.debug('Background requestGc ignored: $e');
    }
  }

  void cleanupBackgroundResources() async {
    if (!backgroundMode.value) return;

    final imageCache = PaintingBinding.instance.imageCache;
    imageCache.clearLiveImages();

    await Future.delayed(const Duration(milliseconds: 250));
    if (!backgroundMode.value) return;
    WidgetsBinding.instance.handleMemoryPressure();
    if (system.isAndroid) await app.notifyLowMemory();

    await Future.delayed(const Duration(seconds: 3));
    if (!backgroundMode.value) return;
    android?.purgeMemory();
    system.purgeMemory();
    windows?.emptyWorkingSet();
    await system.releaseCodePages();
  }

  Future<void> handleStart([
    UpdateTasks? tasks,
    bool includeVpnService = true,
  ]) async {
    startTime ??= DateTime.now();
    RootVpnRoute.log(
      '[启动] handleStart(includeVpnService=$includeVpnService)，启动核心 listener…',
    );
    await clashCore.startListener();
    RootVpnRoute.log('[启动] 核心 listener 已启动');
    if (includeVpnService) {
      final vpnResult = await service?.startVpn();
      RootVpnRoute.log('[启动] VPN service startVpn 返回: $vpnResult');
    }
    if (await RootVpnRoute.enabled) {
      // Original VPN is up (or coming up); root adds a policy route
      // so non-app uids (chroot etc.) enter the same VPN TUN.
      final res = await RootVpnRoute.startRoute();
      if (!res.ok) {
        RootVpnRoute.log('[启动] FAIL 非App进程路由失败，停止 VPN');
        startTime = null;
        await RootVpnRoute.stopRoute();
        await clashCore.stopListener();
        await service?.stopVpn();
        stopUpdateTasks();
        final zh = Intl.getCurrentLocale().toLowerCase().startsWith('zh');
        await showMessage(
          title: zh ? '非App进程路由失败' : 'Non-app routing failed',
          message: TextSpan(
            text:
                '${res.message}\n\n'
                '${zh ? 'VPN 已停止，避免只有 App 走代理、非 App 进程直连。请确认已在 KernelSU / Magisk 给本 App 授权 root 后重试。' : 'The VPN was stopped so non-app processes do not silently go direct. Grant root to this app in KernelSU / Magisk and retry.'}',
          ),
        );
        return;
      }
    }
    final accessControl = config.vpnProps.accessControl;
    if (RootVpnRoute.cloneRouteNeeded(
      accessEnable: accessControl.enable,
      acceptMode: accessControl.mode == AccessControlMode.acceptSelected,
      currentList: accessControl.currentList,
    )) {
      // Clone apps (ColorOS user 999/10) enter the same VPN TUN via
      // root uid routes, following the access-control mode.
      final res = await RootVpnRoute.startCloneRoute(
        accessEnable: accessControl.enable,
        acceptMode: accessControl.mode == AccessControlMode.acceptSelected,
        currentList: accessControl.currentList,
      );
      if (!res.ok) {
        RootVpnRoute.log('[启动] FAIL 分身路由失败，停止 VPN');
        startTime = null;
        await RootVpnRoute.stopCloneRoute();
        if (await RootVpnRoute.enabled) {
          await RootVpnRoute.stopRoute();
        }
        await clashCore.stopListener();
        await service?.stopVpn();
        stopUpdateTasks();
        final zh = Intl.getCurrentLocale().toLowerCase().startsWith('zh');
        await showMessage(
          title: zh ? '分身软件代理失败' : 'Clone app routing failed',
          message: TextSpan(
            text:
                '${res.message}\n\n'
                '${zh ? 'VPN 已停止，避免分身软件直连。请确认已在 KernelSU / Magisk 给本 App 授权 root 后重试。' : 'The VPN was stopped so clone apps do not silently go direct. Grant root to this app in KernelSU / Magisk and retry.'}',
          ),
        );
        return;
      }
    }
    RootVpnRoute.log('[启动] 路由全部完成，VPN/核心运行中');
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setBool('is_vpn_running', true);

    if (system.isAndroid) {
      await service?.setHighPriorityNotification(
        config.vpnProps.highPriorityNotification,
      );
    }
    await startUpdateTasks(tasks);
  }

  Future<void> updateStartTime() async {
    startTime = await clashLib?.getRunTime();
  }

  void updateWakelockState(bool enabled) {
    if (_appController != null) {
      final container = _appController!.context;
      if (container.mounted) {
        final providerContainer = flutter_riverpod.ProviderScope.containerOf(
          container,
          listen: false,
        );
        providerContainer
                .read(providers_state.wakelockStateProvider.notifier)
                .value =
            enabled;
      }
    }
  }

  Future<void> handleStop([bool includeVpnService = true]) async {
    RootVpnRoute.log('[停止] handleStop(includeVpnService=$includeVpnService)');
    startTime = null;
    if (RootVpnRoute.cloneDetected) {
      await RootVpnRoute.stopCloneRoute();
    }
    if (await RootVpnRoute.enabled) {
      // Remove the root route before the VPN TUN goes away.
      final res = await RootVpnRoute.stopRoute();
      if (!res.ok) {
        final zh = Intl.getCurrentLocale().toLowerCase().startsWith('zh');
        unawaited(
          showMessage(
            title: zh ? '非App进程路由清理失败' : 'Route cleanup failed',
            message: TextSpan(
              text:
                  '${res.message}\n\n'
                  '${zh ? '请在 KernelSU / Magisk 给本 App 授权 root 后重新打开再关闭一次，或重启手机清除路由。' : 'Grant root to this app in KernelSU / Magisk, then start and stop once more, or reboot to clear the route.'}',
            ),
          ),
        );
      }
    }
    await clashCore.stopListener();
    if (!includeVpnService) {
      stopUpdateTasks();
      return;
    }
    await service?.stopVpn();
    final prefs = await preferences.sharedPreferencesCompleter.future;
    await prefs?.setBool('is_vpn_running', false);
    if (system.isDesktop) {
      await prefs?.setBool('is_tun_running', false);
    }
    stopUpdateTasks();
  }
}
