package io.github.hhhmb763collab.hidevpnprobe;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
    private static final int TRANSPORT_VPN = NetworkCapabilities.TRANSPORT_VPN;
    private static final int CAP_NOT_VPN = NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
    private static final int TYPE_VPN = 17;
    private static final String[] VPN_IF_PREFIXES = {
            "tun", "tap", "wg", "ppp", "ipsec", "utun", "xfrm", "l2tp", "pptp", "vpn", "gre",
    };
    private static final String[] SETTING_KEYS = {
            "always_on_vpn_app", "always_on_vpn_lockdown", "always_on_vpn_always_on", "vpn",
    };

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
        subtitle.setText("用法：先启动 VPN，未加 LSPosed 作用域运行一次作基线；再把本 App "
                + "加入 Bettbox 隐藏 VPN 作用域，强停后重开。结果直接显示在下方。");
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
                recordEvent(label + " onAvailable " + network);
            }

            @Override
            public void onLost(Network network) {
                recordEvent(label + " onLost " + network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                if (capabilitiesExposeVpn(nc)) {
                    callbackVpnSeen = true;
                }
                recordEvent(label + " onCapabilitiesChanged " + network
                        + " " + capabilitiesSummary(nc));
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                if (lp != null && (isVpnInterfaceName(lp.getInterfaceName())
                        || lp.getHttpProxy() != null)) {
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
                runChecks(false);
            }
        });
    }

    private void runChecks() {
        runChecks(true);
    }

    @SuppressWarnings("deprecation")
    private void runChecks(boolean resetCallbackFlag) {
        if (reportView == null || connectivityManager == null) return;
        if (resetCallbackFlag) {
            callbackVpnSeen = false;
        }

        Report report = new Report();
        StringBuilder b = report.body;
        b.append("probe=").append(APP_VERSION).append('\n');
        b.append("device=").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        b.append("android=").append(Build.VERSION.RELEASE)
                .append(" (sdk=").append(Build.VERSION.SDK_INT).append(")\n");
        b.append("time=").append(new java.util.Date()).append('\n');
        b.append("usage=start VPN; run unscoped as baseline; scope this app to HideVpn; "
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

        Set<String> nativeNames = new LinkedHashSet<>();
        nativeNames.addAll(procNetDev);
        nativeNames.addAll(sysNet);
        for (String name : nativeNames) {
            if (isVpnInterfaceName(name)) {
                report.filesystemVpnInterface = true;
            }
        }

        b.append("\n=== VPN-related settings ===\n");
        for (String key : SETTING_KEYS) {
            String global = readSetting("global", key);
            String secure = readSetting("secure", key);
            String system = readSetting("system", key);
            if (global != null || secure != null || system != null) {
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
        } catch (Throwable t) {
            b.append("error: ").append(t).append('\n');
        }

        b.append("\n=== Java ProxySelector ===\n");
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector == null) {
                b.append("null\n");
            } else {
                List<Proxy> proxies = selector.select(URI.create("https://example.com/"));
                b.append(proxies).append('\n');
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

        boolean javaSeen = report.javaVpnCapabilities
                || report.javaHttpProxy
                || report.javaVpnLinkProperties
                || report.javaVpnNetworkInfo
                || report.javaVpnInterface;
        StringBuilder out = new StringBuilder();
        out.append("=== VERDICT ===\n");
        out.append("Java-level total: ")
                .append(javaSeen ? "DETECTED" : "none").append('\n');
        out.append("  capabilities: ")
                .append(report.javaVpnCapabilities ? "DETECTED" : "none").append('\n');
        out.append("  HTTP proxy: ")
                .append(report.javaHttpProxy ? "DETECTED" : "none").append('\n');
        out.append("  LinkProperties: ")
                .append(report.javaVpnLinkProperties ? "DETECTED" : "none").append('\n');
        out.append("  NetworkInfo: ")
                .append(report.javaVpnNetworkInfo ? "DETECTED" : "none").append('\n');
        out.append("  Java NetworkInterface: ")
                .append(report.javaVpnInterface ? "DETECTED" : "none").append('\n');
        out.append("  callbacks: ")
                .append(callbackVpnSeen ? "DETECTED" : "none").append('\n');
        out.append("  Procfs/sysfs interfaces (Java read): ")
                .append(report.filesystemVpnInterface ? "DETECTED" : "none").append('\n');
        out.append("VPN-related settings present: ")
                .append(report.javaVpnSettings ? "yes" : "no").append('\n');
        out.append("Expected with LSPosed scope active: Java and callback indicators none; ")
                .append("procfs/sysfs may still show tun0.\n\n");
        out.append(testDetails(report));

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
        boolean vpnTransport = nc.hasTransport(TRANSPORT_VPN);
        boolean notVpn = nc.hasCapability(CAP_NOT_VPN);
        int[] capabilities = nc.getCapabilities();
        boolean capabilitiesHasNotVpn = contains(capabilities, CAP_NOT_VPN);
        if (capabilitiesExposeVpn(nc)) {
            report.javaVpnCapabilities = true;
        }
        b.append("hasTransport(VPN)=").append(vpnTransport)
                .append(", hasCapability(NOT_VPN)=").append(notVpn)
                .append(", getCapabilities() contains NOT_VPN=").append(capabilitiesHasNotVpn)
                .append(", capabilities=").append(Arrays.toString(capabilities));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            TransportInfo transportInfo = nc.getTransportInfo();
            b.append(", transportInfo=")
                    .append(transportInfo == null
                            ? "null"
                            : transportInfo.getClass().getName() + " " + transportInfo);
            b.append(", ownerUid=").append(nc.getOwnerUid());
        }
        b.append(", toString=").append(nc).append('\n');
    }

    private void appendLinkProperties(
            StringBuilder b, Report report, String prefix, LinkProperties lp) {
        b.append(prefix).append(": ");
        if (lp == null) {
            b.append("null\n");
            return;
        }
        String interfaceName = lp.getInterfaceName();
        b.append("interfaceName=").append(interfaceName);
        if (isVpnInterfaceName(interfaceName)) {
            report.javaVpnLinkProperties = true;
        }
        List<LinkAddress> addresses = lp.getLinkAddresses();
        b.append(", linkAddresses=").append(addresses);
        String addressText = String.valueOf(addresses).toLowerCase(Locale.ROOT);
        if (addressText.contains("198.51.100.") || addressText.contains("fdfe:dcba")) {
            report.javaVpnLinkProperties = true;
        }
        List<RouteInfo> routes = lp.getRoutes();
        b.append(", routes=").append(routes);
        String routeText = String.valueOf(routes).toLowerCase(Locale.ROOT);
        for (String vpnPrefix : VPN_IF_PREFIXES) {
            if (routeText.contains(vpnPrefix)) {
                report.javaVpnLinkProperties = true;
                break;
            }
        }
        List<InetAddress> dns = lp.getDnsServers();
        b.append(", dns=").append(dns);
        if (String.valueOf(dns).contains("198.51.100.")) {
            report.javaVpnLinkProperties = true;
        }
        ProxyInfo httpProxy = lp.getHttpProxy();
        b.append(", httpProxy=").append(describeProxy(httpProxy));
        if (httpProxy != null) {
            report.javaHttpProxy = true;
        }
        b.append(", toString=").append(lp).append('\n');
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
            return "<" + t.getClass().getSimpleName() + ">";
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

    private static final class Report {
        final StringBuilder body = new StringBuilder();
        boolean javaVpnCapabilities;
        boolean javaVpnLinkProperties;
        boolean javaVpnNetworkInfo;
        boolean javaVpnInterface;
        boolean javaVpnSettings;
        boolean javaHttpProxy;
        boolean filesystemVpnInterface;
    }
}
