<div align="center">

<h1>Bettbox Enhanced</h1>

<p><strong>安卓增强版</strong> — 非 App 进程走代理 · LSPosed 隐藏 VPN · Root 开机自启动</p>

<p>
  <a href="https://github.com/hhhmb763-collab/Bettbox-Enhanced/releases/latest"><img src="https://img.shields.io/github/v/release/hhhmb763-collab/Bettbox-Enhanced?style=flat-square&label=Release&labelColor=1f2328&color=238636" alt="Latest Release" /></a>
  <a href="https://github.com/appshubcc/Bettbox"><img src="https://img.shields.io/badge/Upstream-appshubcc%2FBettbox-0969da?style=flat-square&labelColor=1f2328" alt="Upstream" /></a>
  <img src="https://img.shields.io/badge/Android-arm64%20only-3ddc84?style=flat-square&labelColor=1f2328" alt="Android arm64 only" />
</p>

</div>

基于 [appshubcc/Bettbox](https://github.com/appshubcc/Bettbox) 的安卓增强版（当前基于上游版本见 [`.github/upstream-version.txt`](.github/upstream-version.txt)）。只构建**安卓 arm64 发布版 APK**，版本号从 0.0.1 开始，应用内更新检测指向本仓库。上游发布新版（含 pre 版本）后会自动适配、云端构建并发布新版。

包名：`io.github.hhhmb763collab.bettboxenhanced`（与上游版可共存）

## 增强功能

### 非App进程走代理（Root）

位置：**增强工具 → 非App进程走代理（Root）**

安卓 VPN 只捕获 App 的流量，chroot Ubuntu 等非 App 进程用不了代理。开启后：

- 点启动时检测 root，没授权会提醒去 KernelSU / Magisk 开启，未授权不启动；
- 保留原 VPN，启动后用 root 把非 App 进程（uid 0-9999）的流量也路由进同一个 VPN，chroot 里即可走代理；
- 不开启则完全走原来的 VPN，不检测 root。

原理：`ip rule add priority 8000 uidrange 0-9999 lookup <VPN路由表>`，关闭代理时自动移除。没有另外的捕获引擎，VPN 和核心与上游一致。

验证（chroot 里，用国外站点测，国内站可能被规则直连）：

```bash
curl -s https://ipinfo.io/json
```

出口为代理节点 IP 即生效。使用前请关闭系统「私人 DNS」。

### 诊断日志（非App/分身）

位置：**增强工具 → 诊断日志（非App/分身）**

单独记录增强功能的开关、启动/停止触发方式、访问控制模式与名单、分身计划 uid、root 检测、逐 uid 校验和每条 root 命令输出，不和核心日志混在一起，上限 1000 条。启动日志只显示关键优先级的 `ip rule` 行，完整路由表在手动点「诊断并复制报告」时记录。出问题时：复现问题 → 点「诊断并复制报告」→ 把报告发回，即可定位；自启动问题请用「复制全部」，确保报告含冷启动段。可复制全部、导出为 txt 文件、清空。

### 代理 ColorOS 分身软件（Root）

ColorOS 应用分身跑在另一个安卓用户（user 999，个别机型 user 10）下，主用户的 VPN 访问控制管不到分身，分身流量默认不进 VPN。本增强版支持代理分身软件，需要 root：

- 打开**访问控制**页并授权 root 后，分身软件会单独显示为「应用名（分身）」，可搜索、可勾选，与主应用名单分开保存；
- 白名单模式只代理勾选的分身；黑名单模式代理全部未勾选的分身；访问控制未开启（全局）时分身全部走代理，与主应用一致；
- 启动时用 root 按分身 uid 添加策略路由进同一个 VPN，没授权会提醒去 KernelSU / Magisk 开启，未授权不启动；分身路由的添加/移除/校验记录在「诊断日志」里；
- 首次使用请先打开一次访问控制页授权 root 检测分身，之后全局/黑名单模式会自动代理分身；没有 root 时访问控制页只显示主应用；
- Android 17 禁止跨用户访问回环地址，分身按 VPN 配置连主用户的 127.0.0.1 系统代理会被拦截、判定无网络。v0.0.15 起，分身被 VPN 覆盖时自动跳过系统代理、流量全走 TUN；启动时会主动枚举并缓存分身软件，缓存为空无法确认时会在诊断日志里写明原因。v0.0.16 修复 Root 自启动（冷启动）后分身没网：冷启动按现有分身缓存与访问控制计算计划、跳过系统代理并补齐 root 路由，冷启动段写入诊断日志。真机验证待确认，如自启动后分身仍无网络请「复制全部」诊断日志回传；
- 黑名单模式按主包判断：只勾选排除「应用名（分身）」不能把分身移出 VPN（系统把主包解析到所有用户），要排除分身需同时排除主应用。

### LSPosed 隐藏 VPN（API 102）

本 App 同时是 LSPosed 模块（libxposed API 102）。在 LSPosed 里启用本模块并勾选作用域后，作用域 App 检测不到 VPN 开启，防止检测到开启 VPN；勾选后需重启目标 App。覆盖 Java 层常见检测（NetworkCapabilities 的 VPN 标记、网络类型、tun 网卡枚举等），native 层直接读 `/proc/net/dev` 的检测不在覆盖范围。

### Root 开机自启动

位置：**应用程序设置 → Root 开机自启动**（在原「开机启动」下面）

用 root 的 service.d 脚本开机自启动（KernelSU / Magisk / APatch 通用），优先级最高：等系统启动和首次解锁、等底层网络恢复后再启动，含软重启修复，连通性测试不通自动重启一次，诊断日志在 `/data/adb/service.d/bettbox-enhanced.log`。

- 开启时检测 root，没授权会提醒去 KernelSU / Magisk 开启；
- 与原「开机启动」**二选一互斥**：开启这个会自动关闭那个，反之亦然；
- 关闭时自动移除 service.d 脚本。

## 安装与下载

前往 **[GitHub Releases](https://github.com/hhhmb763-collab/Bettbox-Enhanced/releases/latest)** 下载最新版 `Bettbox-<版本>-android-arm64-v8a.apk` 安装即可。仅支持 arm64 安卓设备；增强功能需要 root（KernelSU / Magisk / APatch）和 LSPosed（隐藏 VPN 功能）。

## 常见问题

- **chroot 出口还是本地 IP？** 先用国外站点测（如 ipinfo.io），国内站（如 cip.cc）可能被你的分流规则直连。再看「非App进程日志」里路由添加和校验结果，并确认系统「私人 DNS」已关闭。
- **开启功能时提示需要 root？** 在 KernelSU / Magisk 的超级用户列表中给 Bettbox Enhanced 授权 root 后再开启/启动。
- **Root 开机自启动没生效？** 看 `/data/adb/service.d/bettbox-enhanced.log`，里面有每一步的诊断和结论提示；没有这个文件说明脚本没被执行（检查 root 管理器是否启用 service.d）。
- **和上游 Bettbox 的区别？** 只多了上面几个增强功能，其余与上游一致；只提供安卓 arm64 版，没有桌面端。

## 构建

云端构建（GitHub Actions）：推送 `v*` 标签即只构建安卓 arm64 发布版 APK 并自动发布 Release。构建使用工具缓存（Android NDK、Rust、Pub、Gradle、Go、规则文件），后续构建直接命中缓存、无需重新下载。签名密钥只放在 GitHub Secrets，不进仓库。

本地构建需要 Flutter、Golang、Rust、Android NDK，入口为 `dart setup.dart android --arch arm64 --env stable`，产物在 `dist/`。

## 致谢与协议

- 上游：[appshubcc/Bettbox](https://github.com/appshubcc/Bettbox)，源于 [FlClash](https://github.com/chen08209/FlClash)
- 核心：[Mihomo](https://github.com/MetaCubeX/mihomo)

本项目采用 [GPL-3.0 License](LICENSE) 开源协议。
