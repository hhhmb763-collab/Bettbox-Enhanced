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
        header.setText("HideVpn Probe " + APP_VERSION);
        header.setTextSize(20f);
        header.setPadding(0, 0, 0, dp(8));
        root.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText("用法：先启动 VPN，不加 LSPosed 作用域运行并点“保存基线”；"
                + "再把本 App 加入 Bettbox 隐藏 VPN 作用域，强停后重开。"
                + "结果和基线对比直接显示在下方。");
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, 0, 0, dp(8));
        root.addView(subtitle);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        Button run = new Button(this);
        run.setText("Run checks / 运行检测");
        run.setAllCaps(false);
        run.setOnClickListener(view -> runChecks());
        buttons.addView(run, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button copy = new Button(this);
        copy.setText("Copy / 复制报告");
        copy.setAllCaps(false);
        copy.setOnClickListener(view -> copyReport());
        buttons.addView(copy, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(buttons);

        LinearLayout baselineButtons = new LinearLayout(this);
        baselineButtons.setOrientation(LinearLayout.HORIZONTAL);

        Button saveBaselineButton = new Button(this);
        saveBaselineButton.setText("Save baseline / 保存基线");
        saveBaselineButton.setAllCaps(false);
        saveBaselineButton.setOnClickListener(view -> saveBaseline());
        baselineButtons.addView(saveBaselineButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button clearBaselineButton = new Button(this);
        clearBaselineButton.setText("Clear baseline / 清除基线");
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
        reportView.setText("Running checks...");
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
            networkCallback = createCallback("default");
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
                callbackRegistered = true;
                recordEvent("default callback registered");
            } catch (Throwable t) {
                networkCallback = null;
                recordEvent("default callback register failed: " + t);
            }
        }

        if (!vpnCallbackRegistered) {
            vpnNetworkCallback = createCallback("vpn-request");
            try {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addTransportType(TRANSPORT_VPN)
                        .removeCapability(CAP_NOT_VPN)
                        .build();
                connectivityManager.registerNetworkCallback(request, vpnNetworkCallback);
                vpnCallbackRegistered = true;
                recordEvent("vpn-request callback registered");
            } catch (Throwable t) {
                vpnNetworkCallback = null;
                recordEvent("vpn-request callback register failed: " + t);
            }
        }
    }

    private ConnectivityManager.NetworkCallback createCallback(final String label) {
        return new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                callbackDataSeen = true;
                recordEvent(label + " onAvailable " + network);
            }

            @Override
            public void onLost(Network network) {
                callbackDataSeen = true;
                recordEvent(label + " onLost " + network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                callbackDataSeen = true;
                if (capabilitiesExposeVpn(nc)) {
                    callbackVpnSeen = true;
                }
                recordEvent(label + " onCapabilitiesChanged " + network
                        + " " + capabilitiesSummary(nc));
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                callbackDataSeen = true;
                if (lp != null && linkPropertiesExposeCoveredVpn(lp)) {
                    callbackVpnSeen = true;
                }
                recordEvent(label + " onLinkPropertiesChanged " + network
                        + " iface=" + (lp == null ? "null" : lp.getInterfaceName())
                        + " httpProxy=" + (lp == null ? "null" : lp.getHttpProxy()));
            }
        };
    }

    private void unregisterNetworkCallback() {
        if (connectivityManager == null) return;
        if (callbackRegistered && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable t) {
                Log.w(TAG, "unregister default callback failed", t);
            } finally {
                callbackRegistered = false;
                networkCallback = null;
            }
        }
        if (vpnCallbackRegistered && vpnNetworkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(vpnNetworkCallback);
            } catch (Throwable t) {
                Log.w(TAG, "unregister vpn-request callback failed", t);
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
        Log.i(TAG, "callback: " + event);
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
        b.append("probe=").append(APP_VERSION).append('\n');
        b.append("device=").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        b.append("android=").append(Build.VERSION.RELEASE)
                .append(" (sdk=").append(Build.VERSION.SDK_INT).append(")\n");
        b.append("time=").append(new java.util.Date()).append('\n');
        b.append("usage=start VPN; run unscoped and save baseline; scope this app to HideVpn; "
                + "force-stop and reopen.\n");

        Network active = connectivityManager.getActiveNetwork();
        b.append("\n=== Active network ===\n");
        if (active == null) {
            b.append("null\n");
        } else {
            appendNetwork(b, report, "active", active);
        }

        Network[] allNetworks = new Network[0];
        b.append("\n=== All networks ===\n");
        try {
            Network[] value = connectivityManager.getAllNetworks();
            if (value != null) {
                allNetworks = value;
            }
        } catch (Throwable t) {
            b.append("getAllNetworks failed: ").append(t).append('\n');
        }
        for (Network network : allNetworks) {
            appendNetwork(b, report, "network", network);
        }
        b.append("count=").append(allNetworks.length).append('\n');

        b.append("\n=== Deprecated NetworkInfo ===\n");
        NetworkInfo activeInfo = connectivityManager.getActiveNetworkInfo();
        appendNetworkInfo(b, report, "active", activeInfo);

        b.append("\n=== Java NetworkInterface ===\n");
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            report.javaInterfaceChecked = true;
            if (interfaces == null) {
                b.append("null\n");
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
            b.append("error: ").append(t).append('\n');
        }

        List<String> procNetDev = readProcNetDev();
        List<String> sysNet = readSysNet();
        b.append("\n=== Procfs /proc/net/dev (read by Java) ===\n")
                .append(procNetDev).append('\n');
        b.append("\n=== Sysfs /sys/class/net (read by Java) ===\n")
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
        b.append("\n=== Native getifaddrs via JNI ===\n")
                .append(nativeIfAddrs).append('\n');
        report.nativeIfAddrsChecked = !isErrorList(nativeIfAddrs);
        for (String name : nativeIfAddrs) {
            if (isVpnInterfaceName(name)) {
                report.nativeIfAddrsVpn = true;
            }
        }

        b.append("\n=== VPN-related settings ===\n");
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
            b.append("Global.").append(key).append('=').append(global).append('\n');
            b.append("Secure.").append(key).append('=').append(secure).append('\n');
            b.append("System.").append(key).append('=').append(system).append('\n');
        }

        b.append("\n=== Network callbacks (last 20) ===\n");
        List<String> events;
        synchronized (callbackEvents) {
            events = new ArrayList<>(callbackEvents);
        }
        if (events.isEmpty()) {
            b.append("none yet\n");
        } else {
            for (String event : events) {
                b.append(event).append('\n');
            }
        }

        b.append("\n=== Default proxy ===\n");
        try {
            appendProxy(b, report, "default", connectivityManager.getDefaultProxy());
            report.httpProxyChecked = true;
        } catch (Throwable t) {
            b.append("error: ").append(t).append('\n');
        }

        b.append("\n=== Java ProxySelector ===\n");
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector == null) {
                b.append("null\n");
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
            b.append("error: ").append(t).append('\n');
        }

        report.callbackVpn = callbackVpnSeen;
        report.callbacksChecked = callbackDataSeen;
        CoverageSection covered = new CoverageSection();
        covered.row("NetworkCapabilities",
                report.capabilitiesChecked, report.javaVpnCapabilities);
        covered.row("NetworkCapabilities.getCapabilities()",
                report.capabilitiesListChecked, report.javaCapabilitiesListVpn);
        covered.row("LinkProperties (interface/addresses/routes)",
                report.linkPropertiesChecked, report.javaVpnLinkProperties);
        covered.row("NetworkInfo",
                report.networkInfoChecked, report.javaVpnNetworkInfo);
        covered.row("Java NetworkInterface",
                report.javaInterfaceChecked, report.javaVpnInterface);
        covered.row("callbacks (since registration)",
                report.callbacksChecked, report.callbackVpn);
        covered.row("settings mention VPN",
                report.settingsChecked, report.javaVpnSettings);

        CoverageSection additional = new CoverageSection();
        additional.row("HTTP proxy",
                report.httpProxyChecked, report.javaHttpProxy);
        additional.row("DNS servers (LinkProperties.getDnsServers())",
                report.dnsChecked, report.javaVpnDns);
        additional.row("Procfs/sysfs (Java read)",
                report.filesystemChecked, report.filesystemVpnInterface);
        additional.row("Native getifaddrs (JNI)",
                report.nativeIfAddrsChecked, report.nativeIfAddrsVpn);

        StringBuilder out = new StringBuilder();
        out.append("=== MODULE-COVERED JAVA SURFACES ===\n");
        out.append("total: ").append(covered.total()).append('\n');
        out.append(covered.rows);
        out.append("\n=== ADDITIONAL / UNCOVERED SURFACES ===\n");
        out.append("total: ").append(additional.total()).append('\n');
        out.append(additional.rows);
        out.append("legend: DETECTED / checked, none / NOT CHECKED\n");
        out.append("\nThis is a module-coverage probe, not proof that VPN is undetectable.\n");
        out.append("For independent validation, also run a third-party VPN detector app.\n");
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
                b, report, "  caps",
                connectivityManager.getNetworkCapabilities(network));
        appendLinkProperties(
                b, report, "  link",
                connectivityManager.getLinkProperties(network));
        appendNetworkInfo(
                b, report, "  info",
                connectivityManager.getNetworkInfo(network));
    }

    private void appendCapabilities(
            StringBuilder b, Report report, String prefix, NetworkCapabilities nc) {
        b.append(prefix).append(": ");
        if (nc == null) {
            b.append("null\n");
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
        b.append("hasTransport(VPN)=").append(vpnTransport)
                .append(", hasCapability(NOT_VPN)=").append(notVpn)
                .append(", getCapabilities() contains NOT_VPN=").append(capabilitiesHasNotVpn)
                .append(", capabilities=").append(Arrays.toString(capabilities));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.append(", transportInfo=")
                    .append(transportInfo == null
                            ? "null"
                            : transportInfo.getClass().getName() + " " + transportInfo);
            b.append(", ownerUid=").append(nc.getOwnerUid());
        }
        b.append(", toString=").append(capabilitiesText).append('\n');
    }

    private void appendLinkProperties(
            StringBuilder b, Report report, String prefix, LinkProperties lp) {
        b.append(prefix).append(": ");
        if (lp == null) {
            b.append("null\n");
            return;
        }
        report.linkPropertiesChecked = true;
        report.httpProxyChecked = true;
        if (linkPropertiesExposeCoveredVpn(lp)) {
            report.javaVpnLinkProperties = true;
        }
        String interfaceName = lp.getInterfaceName();
        b.append("interfaceName=").append(interfaceName);
        List<LinkAddress> addresses = lp.getLinkAddresses();
        b.append(", linkAddresses=").append(addresses);
        List<RouteInfo> routes = lp.getRoutes();
        b.append(", routes=").append(routes);
        try {
            List<InetAddress> dns = lp.getDnsServers();
            report.dnsChecked = true;
            b.append(", dns=").append(dns);
            if (dnsExposesVpn(dns)) {
                report.javaVpnDns = true;
            }
        } catch (Throwable t) {
            b.append(", dns=<error:").append(t.getClass().getSimpleName()).append('>');
        }
        ProxyInfo httpProxy = lp.getHttpProxy();
        b.append(", httpProxy=").append(describeProxy(httpProxy));
        if (httpProxy != null) {
            report.javaHttpProxy = true;
        }
        b.append(", toString=").append(lp).append('\n');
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
        b.append(prefix).append(": ").append(describeProxy(proxy));
        if (proxy != null) {
            report.javaHttpProxy = true;
        }
        b.append('\n');
    }

    private static String describeProxy(ProxyInfo proxy) {
        if (proxy == null) return "null";
        return "host=" + proxy.getHost()
                + ", port=" + proxy.getPort()
                + ", exclusions=" + Arrays.toString(proxy.getExclusionList())
                + ", valid=" + proxy.isValid()
                + ", toString=" + proxy;
    }

    @SuppressWarnings("deprecation")
    private void appendNetworkInfo(
            StringBuilder b, Report report, String prefix, NetworkInfo info) {
        b.append(prefix).append(": ");
        if (info == null) {
            b.append("null\n");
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
        b.append("type=").append(type)
                .append(", typeName=").append(typeName)
                .append(", state=").append(info.getState())
                .append(", subtypeName=").append(subtypeName)
                .append(", toString=").append(info).append('\n');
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
            return "<error:" + t.getClass().getSimpleName() + ">";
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
            names.add("<error: " + t.getClass().getSimpleName() + ">");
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
            names.add("<error: " + t.getClass().getSimpleName() + ">");
        }
        Collections.sort(names);
        return names;
    }

    private static List<String> readNativeIfAddrs() {
        List<String> names = new ArrayList<>();
        if (!NATIVE_LOADED) {
            names.add("<native library not loaded>");
            return names;
        }
        try {
            String[] values = nativeGetIfAddrs();
            if (values == null) {
                names.add("<native returned null>");
            } else {
                for (String value : values) {
                    if (value != null) {
                        names.add(value);
                    }
                }
            }
        } catch (Throwable t) {
            names.add("<native error: " + t.getClass().getSimpleName() + ">");
        }
        Set<String> unique = new LinkedHashSet<>(names);
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return sorted;
    }

    private static String capabilitiesSummary(NetworkCapabilities nc) {
        if (nc == null) return "null";
        String summary = "hasTransport(VPN)=" + nc.hasTransport(TRANSPORT_VPN)
                + " hasCapability(NOT_VPN)=" + nc.hasCapability(CAP_NOT_VPN)
                + " capsHasNotVpn=" + contains(nc.getCapabilities(), CAP_NOT_VPN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            summary += " ownerUid=" + nc.getOwnerUid();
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
        if (!checked) return "NOT CHECKED";
        return detected ? "DETECTED" : "checked, none";
    }

    private static boolean isErrorList(List<String> values) {
        return values != null && values.size() == 1
                && values.get(0) != null && values.get(0).startsWith("<");
    }

    private static boolean isErrorValue(String value) {
        return value != null && value.startsWith("<error:");
    }

    private static int stateCode(boolean checked, boolean detected) {
        if (!checked) return 0;
        return detected ? 2 : 1;
    }

    private static String stateCodeLabel(int code) {
        if (code == 2) return "DETECTED";
        if (code == 1) return "checked, none";
        return "NOT CHECKED";
    }

    private void saveBaseline() {
        Report report = lastReportData;
        if (report == null) {
            Toast.makeText(this, "Run checks first", Toast.LENGTH_SHORT).show();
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
        Toast.makeText(this, "Baseline saved", Toast.LENGTH_SHORT).show();
    }

    private void clearBaseline() {
        getSharedPreferences(BASELINE_PREFS, MODE_PRIVATE).edit().clear().apply();
        Toast.makeText(this, "Baseline cleared", Toast.LENGTH_SHORT).show();
    }

    private void appendBaselineComparison(StringBuilder out, Report report) {
        SharedPreferences prefs = getSharedPreferences(BASELINE_PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean("saved", false)) {
            out.append("\n=== BASELINE COMPARISON ===\n")
                    .append("no baseline saved; run unscoped and tap Save baseline first\n");
            return;
        }
        out.append("\n=== BASELINE COMPARISON ===\n");
        out.append("saved_at=").append(new java.util.Date(prefs.getLong("time", 0L)))
                .append('\n');
        appendComparison(out, "NetworkCapabilities",
                prefs.getInt("capabilities", 0),
                stateCode(report.capabilitiesChecked, report.javaVpnCapabilities));
        appendComparison(out, "NetworkCapabilities.getCapabilities()",
                prefs.getInt("capabilitiesList", 0),
                stateCode(report.capabilitiesListChecked, report.javaCapabilitiesListVpn));
        appendComparison(out, "LinkProperties (interface/addresses/routes)",
                prefs.getInt("linkProperties", 0),
                stateCode(report.linkPropertiesChecked, report.javaVpnLinkProperties));
        appendComparison(out, "NetworkInfo",
                prefs.getInt("networkInfo", 0),
                stateCode(report.networkInfoChecked, report.javaVpnNetworkInfo));
        appendComparison(out, "Java NetworkInterface",
                prefs.getInt("javaInterface", 0),
                stateCode(report.javaInterfaceChecked, report.javaVpnInterface));
        appendComparison(out, "callbacks",
                prefs.getInt("callbacks", 0),
                stateCode(report.callbacksChecked, report.callbackVpn));
        appendComparison(out, "settings",
                prefs.getInt("settings", 0),
                stateCode(report.settingsChecked, report.javaVpnSettings));
        appendComparison(out, "HTTP proxy",
                prefs.getInt("httpProxy", 0),
                stateCode(report.httpProxyChecked, report.javaHttpProxy));
        appendComparison(out, "DNS",
                prefs.getInt("dns", 0),
                stateCode(report.dnsChecked, report.javaVpnDns));
        appendComparison(out, "Procfs/sysfs",
                prefs.getInt("filesystem", 0),
                stateCode(report.filesystemChecked, report.filesystemVpnInterface));
        appendComparison(out, "native getifaddrs",
                prefs.getInt("nativeIfAddrs", 0),
                stateCode(report.nativeIfAddrsChecked, report.nativeIfAddrsVpn));
        out.append("legend=baseline -> current; DETECTED / checked, none / NOT CHECKED\n");
    }

    private static void appendComparison(
            StringBuilder out, String name, int baseline, int current) {
        out.append("  ").append(name).append(": ")
                .append(stateCodeLabel(baseline))
                .append(" -> ")
                .append(stateCodeLabel(current))
                .append('\n');
    }

    private void copyReport() {
        if (lastReport.isEmpty()) return;
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("HideVpnProbe", lastReport));
        Toast.makeText(this, "Report copied", Toast.LENGTH_SHORT).show();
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
            rows.append("  ").append(label).append(": ")
                    .append(stateLabel(checked, found)).append('\n');
        }

        String total() {
            if (detected) {
                return "DETECTED (" + checkedCount + "/" + rowCount + " checked)";
            }
            if (checkedCount == rowCount) return "checked, none";
            return "INCOMPLETE (" + checkedCount + "/" + rowCount + " checked)";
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
