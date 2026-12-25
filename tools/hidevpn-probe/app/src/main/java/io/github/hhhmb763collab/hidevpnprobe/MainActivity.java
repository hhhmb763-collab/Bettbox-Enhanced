package io.github.hhhmb763collab.hidevpnprobe;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.ProxyInfo;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String TAG = "HideVpnProbe";
    private static final String APP_VERSION = "1.0.0";
    private static final String BASELINE_PREFS = "hidevpn_probe_baseline_v3";
    private static final int TRANSPORT_VPN = NetworkCapabilities.TRANSPORT_VPN;
    private static final int CAP_NOT_VPN = NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
    private static final int TYPE_VPN = 17;
    private static final String[] VPN_IF_PREFIXES = {
            "tun", "tap", "wg", "ppp", "ipsec", "utun", "xfrm", "l2tp", "pptp", "vpn", "gre",
    };
    private static final String[] SETTING_KEYS = {
            "always_on_vpn_app", "always_on_vpn_lockdown", "always_on_vpn_always_on", "vpn",
    };
    private static final boolean NATIVE_LOADED;

    static {
        boolean loaded;
        try {
            System.loadLibrary("ifaddrsprobe");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
        NATIVE_LOADED = loaded;
    }

    private ConnectivityManager connectivityManager;
    private TextView reportView;
    private String lastReport = "";
    private ConnectivityManager.NetworkCallback networkCallback;
    private boolean callbackRegistered;
    private ConnectivityManager.NetworkCallback vpnNetworkCallback;
    private boolean vpnCallbackRegistered;
    private final List<String> callbackEvents =
            Collections.synchronizedList(new ArrayList<String>());
    private volatile boolean callbackVpnSeen;
    private volatile boolean callbackDataSeen;
    private Report lastReportData;

    private static native String[] nativeGetIfAddrs();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        connectivityManager =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerNetworkCallback();
        runChecks();
    }

    @Override
    protected void onPause() {
        unregisterNetworkCallback();
        super.onPause();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(14);
        root.setPadding(padding, padding, padding, padding);

        TextView header = new TextView(this);
        header.setText("隐藏 VPN 检测器 " + APP_VERSION);
        header.setTextSize(20f);
        header.setPadding(0, 0, 0, dp(8));
        root.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText("用法：先连上 VPN，先别在 LSPosed 里勾选本 App，跑一次并点“保存基线”；"
                + "再到 LSPosed 里把本 App 加进 Bettbox 隐藏 VPN 的作用域，强停后重新打开。"
                + "下面会直接显示检测结果和基线对比。");
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, 0, 0, dp(8));
        root.addView(subtitle);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        Button run = new Button(this);
        run.setText("重新检测");
        run.setAllCaps(false);
        run.setOnClickListener(view -> runChecks());
        buttons.addView(run, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button copy = new Button(this);
        copy.setText("复制报告");
        copy.setAllCaps(false);
        copy.setOnClickListener(view -> copyReport());
        buttons.addView(copy, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(buttons);

        LinearLayout baselineButtons = new LinearLayout(this);
        baselineButtons.setOrientation(LinearLayout.HORIZONTAL);

        Button saveBaselineButton = new Button(this);
        saveBaselineButton.setText("保存基线");
        saveBaselineButton.setAllCaps(false);
        saveBaselineButton.setOnClickListener(view -> saveBaseline());
        baselineButtons.addView(saveBaselineButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button clearBaselineButton = new Button(this);
        clearBaselineButton.setText("清除基线");
        clearBaselineButton.setAllCaps(false);
        clearBaselineButton.setOnClickListener(view -> clearBaseline());
        baselineButtons.addView(clearBaselineButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(baselineButtons);

        ScrollView scroll = new ScrollView(this);
        reportView = new TextView(this);
        reportView.setTypeface(Typeface.MONOSPACE);
        reportView.setTextSize(12f);
        reportView.setTextIsSelectable(true);
        reportView.setPadding(0, dp(8), 0, 0);
        reportView.setText("正在检测...");
        scroll.addView(reportView, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void registerNetworkCallback() {
        if (connectivityManager == null) return;
        callbackVpnSeen = false;
        callbackDataSeen = false;
        synchronized (callbackEvents) {
            callbackEvents.clear();
        }
        if (!callbackRegistered) {
            networkCallback = createCallback("默认网络");
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
                callbackRegistered = true;
                recordEvent("默认网络回调已注册");
            } catch (Throwable t) {
                networkCallback = null;
                recordEvent("默认网络回调注册失败：" + t);
            }
        }

        if (!vpnCallbackRegistered) {
            vpnNetworkCallback = createCallback("VPN 网络");
            try {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addTransportType(TRANSPORT_VPN)
                        .removeCapability(CAP_NOT_VPN)
                        .build();
                connectivityManager.registerNetworkCallback(request, vpnNetworkCallback);
                vpnCallbackRegistered = true;
                recordEvent("VPN 网络回调已注册");
            } catch (Throwable t) {
                vpnNetworkCallback = null;
                recordEvent("VPN 网络回调注册失败：" + t);
            }
        }
    }

    private ConnectivityManager.NetworkCallback createCallback(final String label) {
        return new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                callbackDataSeen = true;
                recordEvent(label + "：网络可用了 " + network);
            }

            @Override
            public void onLost(Network network) {
                callbackDataSeen = true;
                recordEvent(label + "：网络断开了 " + network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                callbackDataSeen = true;
                if (capabilitiesExposeVpn(nc)) {
                    callbackVpnSeen = true;
                }
                recordEvent(label + "：网络能力变了 " + network
                        + " " + capabilitiesSummary(nc));
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                callbackDataSeen = true;
                if (lp != null && linkPropertiesExposeCoveredVpn(lp)) {
                    callbackVpnSeen = true;
                }
                recordEvent(label + "：链路信息变了 " + network
                        + " 网卡=" + (lp == null || lp.getInterfaceName() == null
                        ? "没有" : lp.getInterfaceName())
                        + " HTTP 代理=" + (lp == null || lp.getHttpProxy() == null
                        ? "没有" : lp.getHttpProxy()));
            }
        };
    }

    private void unregisterNetworkCallback() {
        if (connectivityManager == null) return;
        if (callbackRegistered && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable t) {
                Log.w(TAG, "注销默认网络回调失败", t);
            } finally {
                callbackRegistered = false;
                networkCallback = null;
            }
        }
        if (vpnCallbackRegistered && vpnNetworkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(vpnNetworkCallback);
            } catch (Throwable t) {
                Log.w(TAG, "注销 VPN 网络回调失败", t);
            } finally {
                vpnCallbackRegistered = false;
                vpnNetworkCallback = null;
            }
        }
    }

    private void recordEvent(String event) {
        synchronized (callbackEvents) {
            callbackEvents.add(event);
            while (callbackEvents.size() > 20) {
                callbackEvents.remove(0);
            }
        }
        Log.i(TAG, "网络回调：" + event);
        runOnUiThread(() -> {
            if (!isFinishing()) {
                runChecks();
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void runChecks() {
        if (reportView == null || connectivityManager == null) return;

        Report report = new Report();
        StringBuilder b = report.body;
        b.append("检测器=").append(APP_VERSION).append('\n');
        b.append("设备=").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        b.append("系统=").append(Build.VERSION.RELEASE)
                .append("（SDK ").append(Build.VERSION.SDK_INT).append("）\n");
        b.append("时间=").append(new java.util.Date()).append('\n');
        b.append("用法=先连上 VPN；先在未加作用域时跑一次并点“保存基线”，"
                + "再把本 App 加进隐藏 VPN 作用域，强停后重新打开。\n");

        Network active = connectivityManager.getActiveNetwork();
        b.append("\n=== 当前正在用的网络 ===\n");
        if (active == null) {
            b.append("没有\n");
        } else {
            appendNetwork(b, report, "当前网络", active);
        }

        Network[] allNetworks = new Network[0];
        b.append("\n=== 手机里能看到的全部网络 ===\n");
        try {
            Network[] value = connectivityManager.getAllNetworks();
            if (value != null) {
                allNetworks = value;
            }
        } catch (Throwable t) {
            b.append("获取全部网络失败：").append(t).append('\n');
        }
        for (Network network : allNetworks) {
            appendNetwork(b, report, "网络", network);
        }
        b.append("网络数量=").append(allNetworks.length).append('\n');

        b.append("\n=== 旧版网络信息（NetworkInfo） ===\n");
        NetworkInfo activeInfo = connectivityManager.getActiveNetworkInfo();
        appendNetworkInfo(b, report, "当前网络", activeInfo);

        b.append("\n=== Java 网卡列表（NetworkInterface） ===\n");
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            report.javaInterfaceChecked = true;
            if (interfaces == null) {
                b.append("没拿到列表\n");
            } else {
                List<String> names = new ArrayList<>();
                while (interfaces.hasMoreElements()) {
                    names.add(interfaces.nextElement().getName());
                }
                Collections.sort(names);
                b.append(names).append('\n');
                for (String name : names) {
                    if (isVpnInterfaceName(name)) {
                        report.javaVpnInterface = true;
                    }
                }
            }
        } catch (Throwable t) {
            b.append("出错：").append(t).append('\n');
        }

        List<String> procNetDev = readProcNetDev();
        List<String> sysNet = readSysNet();
        b.append("\n=== 用 Java 直接读 /proc/net/dev ===\n")
                .append(procNetDev).append('\n');
        b.append("\n=== 用 Java 直接读 /sys/class/net ===\n")
                .append(sysNet).append('\n');
        report.filesystemChecked = !isErrorList(procNetDev) || !isErrorList(sysNet);

        Set<String> nativeNames = new LinkedHashSet<>();
        nativeNames.addAll(procNetDev);
        nativeNames.addAll(sysNet);
        for (String name : nativeNames) {
            if (isVpnInterfaceName(name)) {
                report.filesystemVpnInterface = true;
            }
        }

        List<String> nativeIfAddrs = readNativeIfAddrs();
        b.append("\n=== 用 JNI 调原生 getifaddrs ===\n")
                .append(nativeIfAddrs).append('\n');
        report.nativeIfAddrsChecked = !isErrorList(nativeIfAddrs);
        for (String name : nativeIfAddrs) {
            if (isVpnInterfaceName(name)) {
                report.nativeIfAddrsVpn = true;
            }
        }

        b.append("\n=== 和 VPN 有关的系统设置 ===\n");
        for (String key : SETTING_KEYS) {
            String global = readSetting("global", key);
            String secure = readSetting("secure", key);
            String system = readSetting("system", key);
            if (!isErrorValue(global) || !isErrorValue(secure) || !isErrorValue(system)) {
                report.settingsChecked = true;
            }
            if ((global != null && !isErrorValue(global))
                    || (secure != null && !isErrorValue(secure))
                    || (system != null && !isErrorValue(system))) {
                report.javaVpnSettings = true;
            }
            b.append("全局设置.").append(key).append('=').append(global).append('\n');
            b.append("安全设置.").append(key).append('=').append(secure).append('\n');
            b.append("系统设置.").append(key).append('=').append(system).append('\n');
        }

        b.append("\n=== 网络变化回调（最近 20 条） ===\n");
        List<String> events;
        synchronized (callbackEvents) {
            events = new ArrayList<>(callbackEvents);
        }
        if (events.isEmpty()) {
            b.append("暂时没有\n");
        } else {
            for (String event : events) {
                b.append(event).append('\n');
            }
        }

        b.append("\n=== 系统默认代理 ===\n");
        try {
            appendProxy(b, report, "默认代理", connectivityManager.getDefaultProxy());
            report.httpProxyChecked = true;
        } catch (Throwable t) {
            b.append("出错：").append(t).append('\n');
        }

        b.append("\n=== Java 的代理选择（ProxySelector） ===\n");
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector == null) {
                b.append("没有\n");
                report.httpProxyChecked = true;
            } else {
                List<Proxy> proxies = selector.select(URI.create("https://example.com/"));
                b.append(proxies).append('\n');
                report.httpProxyChecked = true;
                if (proxies != null) {
                    for (Proxy proxy : proxies) {
                        if (proxy != null && proxy.type() != Proxy.Type.DIRECT
                                && proxy.address() != null) {
                            report.javaHttpProxy = true;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            b.append("出错：").append(t).append('\n');
        }

        report.callbackVpn = callbackVpnSeen;
        report.callbacksChecked = callbackDataSeen;
        CoverageSection covered = new CoverageSection();
        covered.row("网络能力（NetworkCapabilities）",
                report.capabilitiesChecked, report.javaVpnCapabilities);
        covered.row("能力列表（getCapabilities）",
                report.capabilitiesListChecked, report.javaCapabilitiesListVpn);
        covered.row("链路信息里的网卡名、地址、路由",
                report.linkPropertiesChecked, report.javaVpnLinkProperties);
        covered.row("旧版网络信息（NetworkInfo）",
                report.networkInfoChecked, report.javaVpnNetworkInfo);
        covered.row("Java 网卡列表（NetworkInterface）",
                report.javaInterfaceChecked, report.javaVpnInterface);
        covered.row("注册后收到的网络变化回调",
                report.callbacksChecked, report.callbackVpn);
        covered.row("系统设置里是否出现 VPN",
                report.settingsChecked, report.javaVpnSettings);

        CoverageSection additional = new CoverageSection();
        additional.row("HTTP 代理",
                report.httpProxyChecked, report.javaHttpProxy);
        additional.row("DNS 服务器（getDnsServers）",
                report.dnsChecked, report.javaVpnDns);
        additional.row("直接读 /proc、/sys 里的网卡文件",
                report.filesystemChecked, report.filesystemVpnInterface);
        additional.row("原生网卡列表（JNI getifaddrs）",
                report.nativeIfAddrsChecked, report.nativeIfAddrsVpn);

        StringBuilder out = new StringBuilder();
        out.append("=== 模块应该能隐藏的 Java 检测项 ===\n");
        out.append("总结果：").append(covered.total()).append('\n');
        out.append(covered.rows);
        out.append("\n=== 模块不管、仍可能查出来的检测项 ===\n");
        out.append("总结果：").append(additional.total()).append('\n');
        out.append(additional.rows);
        out.append("状态说明：查到了 / 查过，没查到 / 没检查\n");
        out.append("\n这只是看看隐藏模块能挡住哪些检测方式，不能证明 VPN 一定查不出来。\n");
        out.append("想独立验证，请再用第三方 VPN 检测 App 交叉检查。\n");
        appendBaselineComparison(out, report);
        out.append('\n');
        out.append(testDetails(report));

        lastReportData = report;
        lastReport = out.toString();
        reportView.setText(lastReport);
        logReport(lastReport);
    }

    private static String testDetails(Report report) {
        return report.body.toString();
    }

    private void appendNetwork(
            StringBuilder b, Report report, String label, Network network) {
        b.append('[').append(label).append("] ").append(network).append('\n');
        appendCapabilities(
                b, report, "  能力",
                connectivityManager.getNetworkCapabilities(network));
        appendLinkProperties(
                b, report, "  链路",
                connectivityManager.getLinkProperties(network));
        appendNetworkInfo(
                b, report, "  旧版信息",
                connectivityManager.getNetworkInfo(network));
    }

    private void appendCapabilities(
            StringBuilder b, Report report, String prefix, NetworkCapabilities nc) {
        b.append(prefix).append("：");
        if (nc == null) {
            b.append("没拿到\n");
            return;
        }
        report.capabilitiesChecked = true;
        report.capabilitiesListChecked = true;
        boolean vpnTransport = nc.hasTransport(TRANSPORT_VPN);
        boolean notVpn = nc.hasCapability(CAP_NOT_VPN);
        int[] capabilities = nc.getCapabilities();
        boolean capabilitiesHasNotVpn = contains(capabilities, CAP_NOT_VPN);
        TransportInfo transportInfo = null;
        boolean transportInfoVpn = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            transportInfo = nc.getTransportInfo();
            transportInfoVpn = transportInfo != null
                    && transportInfo.getClass().getSimpleName()
                    .toLowerCase(Locale.ROOT).contains("vpn");
        }
        String capabilitiesText = String.valueOf(nc);
        if (vpnTransport
                || !notVpn
                || transportInfoVpn
                || capabilitiesText.contains("VPN")
                || capabilitiesText.contains("VpnTransportInfo")) {
            report.javaVpnCapabilities = true;
        }
        if (!capabilitiesHasNotVpn) {
            report.javaCapabilitiesListVpn = true;
        }
        b.append("有 VPN 传输=").append(vpnTransport)
                .append("，有 NOT_VPN 能力=").append(notVpn)
                .append("，能力列表里有 NOT_VPN=").append(capabilitiesHasNotVpn)
                .append("，能力列表=").append(Arrays.toString(capabilities));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.append("，传输信息=")
                    .append(transportInfo == null
                            ? "没有"
                            : transportInfo.getClass().getName() + " " + transportInfo);
            b.append("，所属 UID=").append(nc.getOwnerUid());
        }
        b.append("，完整内容=").append(capabilitiesText).append('\n');
    }

    private void appendLinkProperties(
            StringBuilder b, Report report, String prefix, LinkProperties lp) {
        b.append(prefix).append("：");
        if (lp == null) {
            b.append("没拿到\n");
            return;
        }
        report.linkPropertiesChecked = true;
        report.httpProxyChecked = true;
        if (linkPropertiesExposeCoveredVpn(lp)) {
            report.javaVpnLinkProperties = true;
        }
        String interfaceName = lp.getInterfaceName();
        b.append("网卡名=").append(interfaceName);
        List<LinkAddress> addresses = lp.getLinkAddresses();
        b.append("，地址=").append(addresses);
        List<RouteInfo> routes = lp.getRoutes();
        b.append("，路由=").append(routes);
        try {
            List<InetAddress> dns = lp.getDnsServers();
            report.dnsChecked = true;
            b.append("，DNS=").append(dns);
            if (dnsExposesVpn(dns)) {
                report.javaVpnDns = true;
            }
        } catch (Throwable t) {
            b.append("，DNS 没读出来：").append(t.getClass().getSimpleName());
        }
        ProxyInfo httpProxy = lp.getHttpProxy();
        b.append("，HTTP 代理=").append(describeProxy(httpProxy));
        if (httpProxy != null) {
            report.javaHttpProxy = true;
        }
        b.append("，完整内容=").append(lp).append('\n');
    }

    /** Signals HideVpnModule clears; DNS and HTTP proxy are reported as uncovered. */
    private static boolean linkPropertiesExposeCoveredVpn(LinkProperties lp) {
        if (lp == null) return false;
        if (isVpnInterfaceName(lp.getInterfaceName())) return true;
        String addressText = String.valueOf(lp.getLinkAddresses())
                .toLowerCase(Locale.ROOT);
        if (addressText.contains("198.51.100.") || addressText.contains("fdfe:dcba")) {
            return true;
        }
        String routeText = String.valueOf(lp.getRoutes()).toLowerCase(Locale.ROOT);
        for (String vpnPrefix : VPN_IF_PREFIXES) {
            if (routeText.contains(vpnPrefix)) return true;
        }
        return false;
    }

    private static boolean dnsExposesVpn(List<InetAddress> dns) {
        if (dns == null) return false;
        for (InetAddress address : dns) {
            if (address == null) continue;
            String text = String.valueOf(address.getHostAddress()).toLowerCase(Locale.ROOT);
            if (text.contains("198.51.100.") || text.contains("fdfe:dcba")) {
                return true;
            }
        }
        return false;
    }

    private static void appendProxy(
            StringBuilder b, Report report, String prefix, ProxyInfo proxy) {
        b.append(prefix).append("：").append(describeProxy(proxy));
        if (proxy != null) {
            report.javaHttpProxy = true;
        }
        b.append('\n');
    }

    private static String describeProxy(ProxyInfo proxy) {
        if (proxy == null) return "没有";
        return "主机=" + proxy.getHost()
                + "，端口=" + proxy.getPort()
                + "，排除项=" + Arrays.toString(proxy.getExclusionList())
                + "，有效=" + proxy.isValid()
                + "，完整内容=" + proxy;
    }

    @SuppressWarnings("deprecation")
    private void appendNetworkInfo(
            StringBuilder b, Report report, String prefix, NetworkInfo info) {
        b.append(prefix).append("：");
        if (info == null) {
            b.append("没拿到\n");
            return;
        }
        report.networkInfoChecked = true;
        int type = info.getType();
        String typeName = info.getTypeName();
        String subtypeName = info.getSubtypeName();
        if (type == TYPE_VPN
                || "VPN".equalsIgnoreCase(typeName)
                || String.valueOf(info).contains("VPN")
                || (subtypeName != null
                && subtypeName.toLowerCase(Locale.ROOT).contains("vpn"))) {
            report.javaVpnNetworkInfo = true;
        }
        b.append("类型=").append(type)
                .append("，类型名=").append(typeName)
                .append("，状态=").append(info.getState())
                .append("，子类型名=").append(subtypeName)
                .append("，完整内容=").append(info).append('\n');
    }

    private String readSetting(String namespace, String key) {
        try {
            if ("global".equals(namespace)) {
                return Settings.Global.getString(getContentResolver(), key);
            }
            if ("secure".equals(namespace)) {
                return Settings.Secure.getString(getContentResolver(), key);
            }
            return Settings.System.getString(getContentResolver(), key);
        } catch (Throwable t) {
            return "<设置读取失败：" + t.getClass().getSimpleName() + ">";
        }
    }

    private static List<String> readProcNetDev() {
        List<String> names = new ArrayList<>();
        try (BufferedReader reader =
                     new BufferedReader(new FileReader("/proc/net/dev"))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber <= 2) continue;
                int separator = line.indexOf(':');
                if (separator > 0) {
                    names.add(line.substring(0, separator).trim());
                }
            }
        } catch (Throwable t) {
            names.add("<读取失败：" + t.getClass().getSimpleName() + ">");
        }
        Collections.sort(names);
        return names;
    }

    private static List<String> readSysNet() {
        List<String> names = new ArrayList<>();
        try {
            File[] files = new File("/sys/class/net").listFiles();
            if (files != null) {
                for (File file : files) {
                    names.add(file.getName());
                }
            }
        } catch (Throwable t) {
            names.add("<读取失败：" + t.getClass().getSimpleName() + ">");
        }
        Collections.sort(names);
        return names;
    }

    private static List<String> readNativeIfAddrs() {
        List<String> names = new ArrayList<>();
        if (!NATIVE_LOADED) {
            names.add("<原生库没加载上>");
            return names;
        }
        try {
            String[] values = nativeGetIfAddrs();
            if (values == null) {
                names.add("<原生接口返回空>");
            } else {
                for (String value : values) {
                    if (value != null) {
                        names.add(value);
                    }
                }
            }
        } catch (Throwable t) {
            names.add("<原生调用出错：" + t.getClass().getSimpleName() + ">");
        }
        Set<String> unique = new LinkedHashSet<>(names);
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return sorted;
    }

    private static String capabilitiesSummary(NetworkCapabilities nc) {
        if (nc == null) return "没拿到";
        String summary = "有 VPN 传输=" + nc.hasTransport(TRANSPORT_VPN)
                + " 有 NOT_VPN 能力=" + nc.hasCapability(CAP_NOT_VPN)
                + " 能力列表里有 NOT_VPN=" + contains(nc.getCapabilities(), CAP_NOT_VPN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            summary += " 所属 UID=" + nc.getOwnerUid();
        }
        return summary;
    }

    private static boolean capabilitiesExposeVpn(NetworkCapabilities nc) {
        if (nc == null) return false;
        if (nc.hasTransport(TRANSPORT_VPN)) return true;
        if (!nc.hasCapability(CAP_NOT_VPN)) return true;
        if (!contains(nc.getCapabilities(), CAP_NOT_VPN)) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            TransportInfo info = nc.getTransportInfo();
            if (info != null
                    && info.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("vpn")) {
                return true;
            }
        }
        String text = String.valueOf(nc);
        return text.contains("VPN") || text.contains("VpnTransportInfo");
    }

    private static boolean contains(int[] values, int wanted) {
        if (values == null) return false;
        for (int value : values) {
            if (value == wanted) return true;
        }
        return false;
    }

    private static boolean isVpnInterfaceName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String prefix : VPN_IF_PREFIXES) {
            if (lower.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String stateLabel(boolean checked, boolean detected) {
        if (!checked) return "没检查";
        return detected ? "查到了" : "查过，没查到";
    }

    private static boolean isErrorList(List<String> values) {
        return values != null && values.size() == 1
                && values.get(0) != null && values.get(0).startsWith("<");
    }

    private static boolean isErrorValue(String value) {
        return value != null && value.startsWith("<设置读取失败：");
    }

    private static int stateCode(boolean checked, boolean detected) {
        if (!checked) return 0;
        return detected ? 2 : 1;
    }

    private static String stateCodeLabel(int code) {
        if (code == 2) return "查到了";
        if (code == 1) return "查过，没查到";
        return "没检查";
    }

    private void saveBaseline() {
        Report report = lastReportData;
        if (report == null) {
            Toast.makeText(this, "先点一次“重新检测”", Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences(BASELINE_PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean("saved", true)
                .putLong("time", System.currentTimeMillis())
                .putInt("capabilities",
                        stateCode(report.capabilitiesChecked, report.javaVpnCapabilities))
                .putInt("linkProperties",
                        stateCode(report.linkPropertiesChecked, report.javaVpnLinkProperties))
                .putInt("networkInfo",
                        stateCode(report.networkInfoChecked, report.javaVpnNetworkInfo))
                .putInt("javaInterface",
                        stateCode(report.javaInterfaceChecked, report.javaVpnInterface))
                .putInt("callbacks",
                        stateCode(report.callbacksChecked, report.callbackVpn))
                .putInt("settings",
                        stateCode(report.settingsChecked, report.javaVpnSettings))
                .putInt("capabilitiesList",
                        stateCode(report.capabilitiesListChecked, report.javaCapabilitiesListVpn))
                .putInt("httpProxy",
                        stateCode(report.httpProxyChecked, report.javaHttpProxy))
                .putInt("dns",
                        stateCode(report.dnsChecked, report.javaVpnDns))
                .putInt("filesystem",
                        stateCode(report.filesystemChecked, report.filesystemVpnInterface))
                .putInt("nativeIfAddrs",
                        stateCode(report.nativeIfAddrsChecked, report.nativeIfAddrsVpn))
                .apply();
        Toast.makeText(this, "基线已保存", Toast.LENGTH_SHORT).show();
    }

    private void clearBaseline() {
        getSharedPreferences(BASELINE_PREFS, MODE_PRIVATE).edit().clear().apply();
        Toast.makeText(this, "基线已清除", Toast.LENGTH_SHORT).show();
    }

    private void appendBaselineComparison(StringBuilder out, Report report) {
        SharedPreferences prefs = getSharedPreferences(BASELINE_PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean("saved", false)) {
            out.append("\n=== 和基线对比 ===\n")
                    .append("还没保存基线。先在未加作用域时跑一次，再点“保存基线”。\n");
            return;
        }
        out.append("\n=== 和基线对比 ===\n");
        out.append("基线保存时间=").append(new java.util.Date(prefs.getLong("time", 0L)))
                .append('\n');
        appendComparison(out, "网络能力（NetworkCapabilities）",
                prefs.getInt("capabilities", 0),
                stateCode(report.capabilitiesChecked, report.javaVpnCapabilities));
        appendComparison(out, "能力列表（getCapabilities）",
                prefs.getInt("capabilitiesList", 0),
                stateCode(report.capabilitiesListChecked, report.javaCapabilitiesListVpn));
        appendComparison(out, "链路信息里的网卡名、地址、路由",
                prefs.getInt("linkProperties", 0),
                stateCode(report.linkPropertiesChecked, report.javaVpnLinkProperties));
        appendComparison(out, "旧版网络信息（NetworkInfo）",
                prefs.getInt("networkInfo", 0),
                stateCode(report.networkInfoChecked, report.javaVpnNetworkInfo));
        appendComparison(out, "Java 网卡列表（NetworkInterface）",
                prefs.getInt("javaInterface", 0),
                stateCode(report.javaInterfaceChecked, report.javaVpnInterface));
        appendComparison(out, "注册后收到的网络变化回调",
                prefs.getInt("callbacks", 0),
                stateCode(report.callbacksChecked, report.callbackVpn));
        appendComparison(out, "系统设置里是否出现 VPN",
                prefs.getInt("settings", 0),
                stateCode(report.settingsChecked, report.javaVpnSettings));
        appendComparison(out, "HTTP 代理",
                prefs.getInt("httpProxy", 0),
                stateCode(report.httpProxyChecked, report.javaHttpProxy));
        appendComparison(out, "DNS 服务器",
                prefs.getInt("dns", 0),
                stateCode(report.dnsChecked, report.javaVpnDns));
        appendComparison(out, "直接读 /proc、/sys 里的网卡文件",
                prefs.getInt("filesystem", 0),
                stateCode(report.filesystemChecked, report.filesystemVpnInterface));
        appendComparison(out, "原生网卡列表（JNI getifaddrs）",
                prefs.getInt("nativeIfAddrs", 0),
                stateCode(report.nativeIfAddrsChecked, report.nativeIfAddrsVpn));
        out.append("状态说明：基线 → 当前；查到了 / 查过，没查到 / 没检查\n");
    }

    private static void appendComparison(
            StringBuilder out, String name, int baseline, int current) {
        out.append("  ").append(name).append("：")
                .append(stateCodeLabel(baseline))
                .append(" → ")
                .append(stateCodeLabel(current))
                .append('\n');
    }

    private void copyReport() {
        if (lastReport.isEmpty()) return;
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("HideVpnProbe", lastReport));
        Toast.makeText(this, "报告已复制", Toast.LENGTH_SHORT).show();
    }

    private static void logReport(String report) {
        for (String line : report.split("\n")) {
            Log.i(TAG, line);
        }
    }

    private static final class CoverageSection {
        private final StringBuilder rows = new StringBuilder();
        private boolean detected;
        private int checkedCount;
        private int rowCount;

        void row(String label, boolean checked, boolean found) {
            rowCount++;
            if (checked) {
                checkedCount++;
                if (found) detected = true;
            }
            rows.append("  ").append(label).append("：")
                    .append(stateLabel(checked, found)).append('\n');
        }

        String total() {
            if (detected) {
                return "查到了（查了 " + checkedCount + "/" + rowCount + " 项）";
            }
            if (checkedCount == rowCount) return "查过，没查到";
            return "没查全（查了 " + checkedCount + "/" + rowCount + " 项）";
        }
    }

    private static final class Report {
        final StringBuilder body = new StringBuilder();
        boolean javaVpnCapabilities;
        boolean javaVpnLinkProperties;
        boolean javaVpnNetworkInfo;
        boolean javaVpnInterface;
        boolean javaVpnSettings;
        boolean javaVpnDns;
        boolean javaHttpProxy;
        boolean filesystemVpnInterface;
        boolean javaCapabilitiesListVpn;
        boolean nativeIfAddrsVpn;
        boolean callbackVpn;
        boolean capabilitiesChecked;
        boolean linkPropertiesChecked;
        boolean networkInfoChecked;
        boolean javaInterfaceChecked;
        boolean callbacksChecked;
        boolean settingsChecked;
        boolean dnsChecked;
        boolean capabilitiesListChecked;
        boolean httpProxyChecked;
        boolean filesystemChecked;
        boolean nativeIfAddrsChecked;
    }
}
