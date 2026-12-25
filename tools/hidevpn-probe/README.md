# HideVpn Probe

独立的 Android VPN 检测测试软件，用来验证 Bettbox Enhanced 的 LSPosed 隐藏 VPN 模块是否真的改变了目标 App 看到的系统状态。它不包含 Xposed 元数据，不修改 Bettbox Enhanced，也不会启动 VPN。

## 获取 APK

云端工作流见 `.github/workflows/hidevpn-probe.yaml`。PR 页面或 Actions 页面可以下载 `HideVpnProbe-android` artifact。

构建使用独立 Gradle 项目：

- compileSdk/targetSdk 35，minSdk 26，Java 17
- AGP 8.7.3，Gradle 8.9
- Release 使用仓库 `KEYSTORE` / `KEY_ALIAS` / `STORE_PASSWORD` / `KEY_PASSWORD` secrets 签名；缺失时回退 debug 签名

## 使用方法

1. 先启动 Bettbox Enhanced 的 VPN（或其他 VPN），让 `tun*` 等 VPN 接口存在。
2. 在未把本 App 加入 LSPosed 作用域时打开本 App，点 **Run checks**。正常应看到 `Java-level VPN indicators: DETECTED` 且 native 接口也检测到 VPN。
3. 在 LSPosed 启用 Bettbox Enhanced 的隐藏 VPN 模块，并把本 App 加入作用域；强停本 App 后重新打开，再点 **Run checks**。
4. 预期：Java API、回调、`NetworkInterface` 枚举看不到 VPN；但 `/proc/net/dev`、`/sys/class/net` 这类 native 读取仍可能看到 `tun0`。模块声明并不覆盖 native 检测。
5. 若启用模块后 Java 仍显示 DETECTED，点 **Copy report** 回传报告即可定位具体漏掉的 API。

**所有日志直接显示在 App 界面里**：下方滚动文本区就是当前报告，网络变化时会自动刷新，也可以点按钮手动重新检测或复制全文。logcat 只是可选的辅助通道，tag 与报告中的 `HideVpnProbe` 一致：

```bash
adb logcat -s HideVpnProbe
```

## 检测内容

- `NetworkCapabilities`：`hasTransport`、`hasCapability`、`getCapabilities()`、`getTransportInfo()`、`getOwnerUid()`、`toString()`
- `LinkProperties`：接口名、地址、路由、DNS
- `ConnectivityManager` 主动查询与 `NetworkCallback` 推送结果
- `NetworkInfo` 的 type/typeName
- Java `NetworkInterface` 枚举
- `/proc/net/dev`、`/sys/class/net` native 接口枚举
- `Settings.Global/Secure/System` 中含 `vpn` 的键
