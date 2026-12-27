<div align="center">

<h1>Bettbox Enhanced</h1>

<p><strong>Bettbox 的 Android 增强版</strong><br>非 App 进程代理 · LSPosed 隐藏 VPN · Root 开机自启动</p>

<p>
  <a href="https://github.com/hhhmb763-collab/Bettbox-Enhanced/releases/latest"><img src="https://img.shields.io/github/v/release/hhhmb763-collab/Bettbox-Enhanced?style=flat-square&label=Release&labelColor=1f2328&color=238636" alt="Latest Release" /></a>
  <a href="https://github.com/appshubcc/Bettbox"><img src="https://img.shields.io/badge/Upstream-appshubcc%2FBettbox-0969da?style=flat-square&labelColor=1f2328" alt="Upstream" /></a>
  <img src="https://img.shields.io/badge/Android-arm64%20only-3ddc84?style=flat-square&labelColor=1f2328" alt="Android arm64 only" />
</p>

</div>

## 简介

Bettbox Enhanced 是基于 [appshubcc/Bettbox](https://github.com/appshubcc/Bettbox) 的 Android 增强版，包名为 `io.github.hhhmb763collab.bettboxenhanced`，可与上游版本共存。

本仓库仅提供 **Android arm64-v8a** 发布包。当前适配的上游版本见 [`.github/upstream-version.txt`](.github/upstream-version.txt)。上游发布新版本后，本仓库会适配并发布更新；应用内更新检测指向本仓库。

普通代理功能与 Mihomo 内核来自上游；本仓库在此外增加以下功能。

## 功能特性

### 非 App 进程走代理（Root）

Android VPN 通常只捕获 App 的流量，chroot Linux 等非 App 进程不会进入 VPN。启用该功能后：

- 启动代理时检测 root，未授权时会提示前往 KernelSU、Magisk 或 APatch 授权；
- 保留原 VPN，不改变核心与代理协议，通过 root 将 UID 0-9999 的流量也路由进同一个 VPN（热点 DNS 代理 UID 1052 除外，避免热点客户端拿到 fake-ip 显示网络不可用）；
- 停止代理时自动移除相关策略路由；
- 不启用该功能时完全使用原 VPN，不进行 root 检测。

使用前请关闭系统「私人 DNS」。可以在 chroot 中执行以下命令确认出口：

```bash
curl -s https://ipinfo.io/json
```

国内站点可能按分流规则直连，建议使用国外站点测试。更完整的规则和路由校验结果可在诊断日志中查看。

### ColorOS 应用分身代理（Root）

ColorOS 应用分身运行在独立用户（通常为 user 999，个别机型为 user 10）中，主用户的 VPN 访问控制默认无法覆盖分身。

- 访问控制页可识别并单独勾选分身应用，显示为「应用名（分身）」；
- 白名单模式代理已勾选的分身，黑名单模式代理未勾选的分身，全局模式跟随主应用设置；
- 启动代理时通过 root 为分身 UID 添加策略路由，停止时移除；执行结果和逐项校验写入诊断日志；
- 黑名单模式按主包判断：只勾选排除「应用名（分身）」不会把分身移出 VPN，需要同时排除主应用；
- Android 17 会拦截跨用户回环地址。分身被 VPN 覆盖时，当前实现会跳过系统代理，让流量直接走 TUN，并在启动时枚举、缓存分身应用；无法确认时会记录原因。

首次使用请先在访问控制页完成 root 授权。分身联网与自启动适配仍在真机验证中，详见[已知事项](#已知事项)。

### LSPosed 隐藏 VPN（API 102）

本 App 同时是 LSPosed 模块（libxposed API 102）。在 LSPosed 中启用模块并勾选需要隐藏 VPN 的 App，然后强停并重启目标 App。每个被勾选的 App 进程会分别加载 Hook，未勾选的 App 不受影响。

当前构建覆盖 Java 层常见检测，包括 `NetworkCapabilities` 的 VPN 传输标记、`NetworkInfo` 类型、`LinkProperties` 接口名、`NetworkInterface` 枚举、VPN 相关系统设置和网络回调。native/JNI 层还会在每个作用域进程里额外隐藏常用网卡枚举，包括 `getifaddrs`、`if_nameindex`、`if_nametoindex`、`if_indextoname` 和 `ioctl(SIOCGIFCONF)`。

以下检测仍可能发现 VPN：直接读 `/proc` 或 `/sys`、DNS、HTTP 代理、原始 netlink，以及 32 位目标进程的 native Hook。该模块用于降低常见检测的命中率，不能保证所有 App 都无法检测。

### 诊断日志（非App/分身）

位置：**增强工具 → 诊断日志（非App/分身）**

单独记录增强功能的开关、启动/停止触发方式、访问控制模式与名单、分身计划 UID、root 检测、逐 UID 校验和 root 命令输出，与核心日志分开保存，上限 1000 条。启动日志只显示关键优先级的策略路由行；完整路由表在手动生成诊断报告时记录。

出现问题时，先复现问题，再点击「诊断并复制报告」或「复制全部」：

- 普通问题使用「诊断并复制报告」；
- 自启动问题使用「复制全部」，确保报告包含冷启动段。

报告可复制或导出为 txt，也可清空。

### Root 开机自启动

位置：**应用程序设置 → Root 开机自启动**（在原「开机启动」下方）

使用 root 的 `service.d` 脚本实现开机自启动，兼容 KernelSU、Magisk 和 APatch：

- 等待系统启动、首次解锁和底层网络恢复后再启动代理；
- 包含软重启修复；连通性测试失败时会自动重试一次；
- 开启时检测 root，未授权会提示前往 KernelSU、Magisk 或 APatch 授权；
- 与原「开机启动」二选一互斥：开启其中一个会自动关闭另一个；
- 关闭时会移除 `service.d` 脚本。

执行日志位于 `/data/adb/service.d/bettbox-enhanced.log`。

## 安装

前往 [GitHub Releases](https://github.com/hhhmb763-collab/Bettbox-Enhanced/releases/latest) 下载最新版 `Bettbox-<版本>-android-arm64-v8a.apk` 安装。

- 仅支持 Android arm64 设备；
- 非 App 进程代理、ColorOS 分身代理和 Root 开机自启动需要 root（KernelSU / Magisk / APatch）；
- LSPosed 隐藏 VPN 需要 LSPosed 和 libxposed API 102；
- 安装增强功能后，需要在对应页面授予 root 权限并重启 VPN。

## 常见问题

**chroot 的出口仍是本地 IP？**

先使用国外站点（如 `ipinfo.io`）测试，国内站点可能被分流规则直连；再确认系统「私人 DNS」已关闭，并查看诊断日志中的路由添加和校验结果。

**开启功能时提示需要 root？**

在 KernelSU、Magisk 或 APatch 的超级用户列表中为 Bettbox Enhanced 授权 root，然后重试。

**Root 开机自启动没有生效？**

检查 `/data/adb/service.d/bettbox-enhanced.log` 是否生成，以及 root 管理器是否启用了 `service.d`。没有日志通常说明脚本没有执行。

**修改访问控制后没有立即生效？**

访问控制变更在 VPN 运行中不会立即应用，需要停止后重新启动 VPN（或按界面提示重启）。

**和上游 Bettbox 有什么区别？**

普通代理功能和核心与上游保持一致，本仓库主要增加上述增强功能，并只提供 Android arm64 版本。

**为什么只有 arm64？**

本项目只维护 arm64-v8a 发布包，不提供 32 位或桌面端构建。

## 已知事项

- ColorOS 分身联网与自启动修复（v0.0.15 手动启动、v0.0.16 冷启动/自启动）仍需真机验证，不代表所有机型都已解决。如自启动后分身仍无网络，请提供「复制全部」诊断日志。
- 非 App 进程代理通过 UID 0-9999 的策略路由实现，部分系统 UID 应用也可能被纳入代理。
- 访问控制修改不会对运行中的 VPN 立即生效，需要停止后重新启动。
- LSPosed 隐藏 VPN 只能覆盖其已 Hook 的检测路径，具体限制见上文章节。

## 构建

发布构建由 GitHub Actions 完成：推送 `v*` 标签会构建一次 Android arm64-v8a release，并发布 APK 与 `sha256sums.txt`。构建使用 NDK、Rust、Pub、Gradle、Go 和规则文件缓存；签名密钥只保存在仓库 Secrets 中。

本地构建需要 Flutter、Go、Rust、Android SDK、Android NDK 和 CMake。执行：

```bash
dart setup.dart android --arch arm64 --env stable
```

产物位于 `dist/`。

## 反馈与贡献

欢迎通过 [Issues](https://github.com/hhhmb763-collab/Bettbox-Enhanced/issues) 反馈问题。提交前请先搜索已有 Issue，并提供设备型号、Android 版本、复现步骤和相关日志。

反馈时请先移除日志中的敏感信息，不要上传签名密钥、账号或包含隐私的完整日志。主程序代码变更请提交 Pull Request 到 `main` 分支。

## 致谢

- 上游：[appshubcc/Bettbox](https://github.com/appshubcc/Bettbox)，源于 [FlClash](https://github.com/chen08209/FlClash)
- 核心：[Mihomo](https://github.com/MetaCubeX/mihomo)

## 许可证

本项目采用 [GPL-3.0 License](LICENSE) 开源协议。
