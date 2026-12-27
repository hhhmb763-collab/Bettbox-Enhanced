# AGENTS.md — Bettbox Enhanced

基于 appshubcc/Bettbox 的安卓增强版。只构建安卓 arm64 发布版 APK，云端构建，版本号 0.0.x 补丁递增（pubspec `+build` 同步 +1），APK 文件名带版本号 `Bettbox-<版本>-android-arm64-v8a.apk`。更新检测指向本仓库；上游新版（含 pre）每 6 小时自动适配、构建发布。不要与旧 Bettbox TProxy 或 FlClash Enhanced 串台：包名、脚本名、日志名保持本项目自己的。

## 构建方式

- 云端构建 only（GitHub Actions `.github/workflows/build.yaml`）：推送 `v*` 标签触发，只构建一次安卓 arm64 release 并自动发布 Release（含 APK 与 `sha256sums.txt`）；main 推送不构建发布包。
- CMake 3.22.1 由 workflow 缓存并在缺失时安装；App 的 CMake 构建固定 `arm64-v8a`（`defaultConfig.externalNativeBuild.cmake.abiFilters`，不要改成 `ndk.abiFilters`，会与 Flutter `--split-per-abi` 冲突），否则会重复编四个 ABI。
- 打 tag 前先 push main 并确认远程 head 一致，再单独推 tag，避免 tag 构建旧代码。
- 构建缓存：main 保存、tag 恢复（tag 作用域缓存下个 tag 读不到）；缓存含 NDK/Rust/Pub/Gradle/Go/规则文件。
- Analyze 步骤覆盖增强层文件并运行 `flutter test test/plugins/clone_apps_test.dart`。
- Release notes 放 `release-notes/v<版本>.md`，只写本版 3–5 条短句，一条一行，只写关键变化。
- 签名密钥只在 GitHub Secrets，不进仓库、不复述。发布后核验：资产存在、文件名带版本、仅 arm64-v8a、含 `META-INF/xposed/` 元数据（含 `native_init.list`）和 `libbettboxhidevpn.so`、apksigner verify 通过、sha256 与 `sha256sums.txt` 一致。
- 本地构建入口 `dart setup.dart android --arch arm64 --env stable`，产物 `dist/`；日常发布不走本地。

## 目录结构（增强层）

- `lib/plugins/root_vpn_route.dart`：非App进程走代理、分身枚举/路由、诊断日志、Root 开机自启动的 Dart 侧逻辑。
- `lib/plugins/clone_apps.dart`：分身纯逻辑（CloneApp、覆盖判断），可单元测试，不要把 root/service 依赖塞进来。
- `lib/plugins/service.dart`：MethodChannel 封装；`startVpn()` 在此拦截系统代理（见下）。
- `lib/state/global_tasks.dart` / `lib/controller.dart`：启动/停止路径，root 检测与分身路由触发。
- `android/.../rootroute/`：root 脚本执行（路由、诊断、service.d 自启动）。
- `android/.../services/BettboxVpnService.kt`：VpnService，`setHttpProxy(127.0.0.1)` 在此。
- `xposed/HideVpnModule.java`：LSPosed API 102 隐藏 VPN（同包模块，作用域自选）。
- `android/app/src/main/cpp/hidevpn_native.c`：LSPosed native hook，按进程加载，隐藏 native 网卡枚举（`getifaddrs`、`if_nameindex`、`if_nametoindex`、`if_indextoname`、`ioctl(SIOCGIFCONF)` 等）。
- `android/app/src/main/resources/META-INF/xposed/native_init.list`：声明 native hook 库 `libbettboxhidevpn.so`；`HideVpnModule` 在作用域进程里加载它。
- `.github/upstream-version.txt`：已适配上游版本。

## 约定

- 四项增强功能上游适配时必须保留：非App进程走代理（Root，保留原 VPN、uidrange 0-1051/1053-9999 策略路由 priority 8000，规则带 `iif lo` 只劫本机流量；热点 DNS 代理 uid 1052 AID_DNS_TETHER 必须排除，否则热点客户端拿到 fake-ip 显示网络不可用；分身清理只删自己 priority+iif lo+uidrange 的规则，禁止删光 priority 1000）、LSPosed 隐藏 VPN、诊断日志、Root 开机自启动（与原开机启动互斥）。
- LSPosed 隐藏 VPN 的 native hook 只处理网卡枚举，直接读 `/proc`、`/sys`、DNS 和 HTTP 代理仍未覆盖；native 库加载失败、目标进程 ABI 不匹配时不能影响 Java 层 Hook。native 库使用 NDK 28.2.13676358 和 CMake 3.22.1 构建，arm64/x86_64 保留 16KB 页对齐。
- ColorOS 分身：user 999（兼容 10），访问控制显示「应用名（分身）」，条目存 `userId:packageName`，VpnService 侧过滤带冒号条目；root uid 路由 priority 1000；请求页显示「应用名（分身）」+ 图标。
- Android 17 跨 profile loopback 拦截：分身被 VPN 覆盖时跳过 `setHttpProxy` 全走 TUN，判断在 `Service.startVpn()` + `RootVpnRoute.shouldSkipSystemProxyForClones()`，分身缓存持久化且启动路径主动枚举刷新，缓存为空无法确认时日志写明原因不静默。黑名单按主包判断（系统把主包解析到所有用户）。
- 诊断日志标准：启动/停止分段记录模式、名单、分身 uid、逐 uid 校验、root 命令完整输出与退出码；启动日志只显示关键优先级（0/1000/8000/8001）的 `ip rule` 行防刷屏，完整 `ip rule` 表只在手动「诊断并复制报告」时记录；上限 1000 条。冷启动（自启动）段也写入同一诊断日志，自启动问题回传需「复制全部」。
- TUN 地址 198.51.100.1，DNS 198.51.100.2，IPv6 fdfe:dcba:9876::1/126（TUN 实际有该地址才加 IPv6 规则）。
- 不做透明代理；不开启增强功能时完全走原 VPN、不检测 root。

## 注意事项

- 分身联网修复（v0.0.15 手动启动、v0.0.16 冷启动/自启动）真机验证待确认，不要写成已解决；用户回传诊断报告后按日志定位。
- 访问控制改动运行中不立即生效，需停止后重新启动（或点重启提示）。
- 非App规则 uidrange 0-9999 会把系统 uid 应用带进代理，白名单管不到这一层，已知副作用。
- Manifest `android:description` 必须是字符串资源引用，写死文字 AAPT 报错。
- Maven 镜像初始化必须 Google 镜像优先并保留 `gradlePluginPortal()`、`google()`。
