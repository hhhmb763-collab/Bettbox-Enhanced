package io.github.hhhmb763collab.bettboxenhanced.xposed;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * LSPosed module (libxposed API 102) bundled in Bettbox Enhanced.
 *
 * Scope is chosen by the user in LSPosed Manager (staticScope=false).
 * Inside a scoped app, every Java-level VPN check is answered as if
 * no VPN were on:
 *  - NetworkCapabilities: TRANSPORT_VPN stripped, NOT_VPN asserted,
 *    VpnTransportInfo dropped, both in the object fields (when the
 *    app receives it from ConnectivityManager) and in the getters.
 *  - NetworkInfo: VPN type rewritten to Wi-Fi.
 *  - LinkProperties: VPN interface name (tun/wg/...) shown as wlan0.
 *  - NetworkInterface enumeration: VPN interfaces removed.
 *
 * This only affects detection inside scoped apps. Routing, the VPN
 * itself and unscoped apps are untouched. Native detection
 * (getifaddrs, /proc/net/dev) is outside what a Java module can cover.
 * In root transparent-proxy mode there is no VPN at all, so scoped
 * apps see no VPN either way.
 */
public class HideVpnModule extends XposedModule {

    private static final String TAG = "BettboxHideVpn";

    private static final int TRANSPORT_WIFI = 1;
    private static final int TRANSPORT_VPN = 4;
    private static final int NET_CAPABILITY_NOT_VPN = 15;
    private static final int TYPE_WIFI = 1;
    private static final int TYPE_VPN = 17;

    private int installedHooks;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!param.isFirstPackage()) {
            return;
        }
        String pkg = param.getPackageName();
        // Never hook ourselves or SystemUI; scope is for target apps.
        if (pkg.startsWith("io.github.hhhmb763collab.bettboxenhanced")
                || "com.android.systemui".equals(pkg)) {
            return;
        }
        ClassLoader cl = param.getDefaultClassLoader();
        installCapabilitiesHooks(cl);
        installNetworkInfoHooks(cl);
        installLinkPropertiesHooks(cl);
        installConnectivityHooks(cl);
        installNetworkInterfaceHooks();
        log(Log.INFO, TAG, "hide-vpn hooks in " + pkg + " count=" + installedHooks);
    }

    // ------------------------------------------------------- capabilities

    private void installCapabilitiesHooks(ClassLoader cl) {
        tryHook(cl, "android.net.NetworkCapabilities", "hasTransport", chain ->
                Integer.valueOf(TRANSPORT_VPN).equals(chain.getArg(0))
                        ? Boolean.FALSE : chain.proceed());
        tryHook(cl, "android.net.NetworkCapabilities", "hasCapability", chain ->
                Integer.valueOf(NET_CAPABILITY_NOT_VPN).equals(chain.getArg(0))
                        ? Boolean.TRUE : chain.proceed());
        tryHook(cl, "android.net.NetworkCapabilities", "getTransportInfo", chain -> {
            Object result = chain.proceed();
            return isVpnObject(result) ? null : result;
        });
        // int[] of transports: drop VPN, keep at least Wi-Fi.
        tryHook(cl, "android.net.NetworkCapabilities", "getTransportTypes", chain -> {
            Object result = chain.proceed();
            if (!(result instanceof int[])) return result;
            List<Integer> kept = new ArrayList<>();
            for (int t : (int[]) result) {
                if (t != TRANSPORT_VPN) kept.add(t);
            }
            if (kept.isEmpty()) kept.add(TRANSPORT_WIFI);
            int[] out = new int[kept.size()];
            for (int i = 0; i < kept.size(); i++) out[i] = kept.get(i);
            return out;
        });
        tryHook(cl, "android.net.NetworkCapabilities", "toString", chain -> {
            Object result = chain.proceed();
            if (result instanceof String) {
                return ((String) result)
                        .replace("VPN", "WIFI")
                        .replace("VpnTransportInfo", "WifiInfo");
            }
            return result;
        });
    }

    /** Mutates a received NetworkCapabilities into its no-VPN form. */
    private static void sanitizeCapabilities(Object nc) {
        if (nc == null) return;
        try {
            Field transportsF = findField(nc.getClass(), "mTransportTypes");
            Field capsF = findField(nc.getClass(), "mNetworkCapabilities");
            if (transportsF == null || capsF == null) return;
            long transports = transportsF.getLong(nc);
            if ((transports & (1L << TRANSPORT_VPN)) == 0) return;
            long newTransports = transports & ~(1L << TRANSPORT_VPN);
            if (newTransports == 0) newTransports = 1L << TRANSPORT_WIFI;
            transportsF.setLong(nc, newTransports);
            capsF.setLong(nc, capsF.getLong(nc) | (1L << NET_CAPABILITY_NOT_VPN));
            Field infoF = findField(nc.getClass(), "mTransportInfo");
            if (infoF != null && isVpnObject(infoF.get(nc))) {
                infoF.set(nc, null);
            }
            Field ownerF = findField(nc.getClass(), "mOwnerUid");
            if (ownerF != null) ownerF.setInt(nc, -1);
        } catch (Throwable ignored) {
            // Getter hooks still cover the common checks.
        }
    }

    // --------------------------------------------------------- network info

    private void installNetworkInfoHooks(ClassLoader cl) {
        tryHook(cl, "android.net.NetworkInfo", "getType", chain -> {
            Object result = chain.proceed();
            return Integer.valueOf(TYPE_VPN).equals(result) ? TYPE_WIFI : result;
        });
        tryHook(cl, "android.net.NetworkInfo", "getTypeName", chain -> {
            Object result = chain.proceed();
            return "VPN".equals(result) ? "WIFI" : result;
        });
        tryHook(cl, "android.net.NetworkInfo", "getSubtypeName", chain -> {
            Object result = chain.proceed();
            return result instanceof String
                    && ((String) result).toLowerCase(Locale.ROOT).contains("vpn")
                    ? "" : result;
        });
        tryHook(cl, "android.net.NetworkInfo", "toString", chain -> {
            Object result = chain.proceed();
            return result instanceof String
                    ? ((String) result).replace("VPN", "WIFI") : result;
        });
    }

    private static void sanitizeNetworkInfo(Object info) {
        if (info == null) return;
        try {
            Field typeF = findField(info.getClass(), "mNetworkType");
            if (typeF == null || typeF.getInt(info) != TYPE_VPN) return;
            typeF.setInt(info, TYPE_WIFI);
            Field subtypeF = findField(info.getClass(), "mSubtype");
            if (subtypeF != null) subtypeF.setInt(info, 0);
            Field typeNameF = findField(info.getClass(), "mTypeName");
            if (typeNameF != null) typeNameF.set(info, "WIFI");
            Field subtypeNameF = findField(info.getClass(), "mSubtypeName");
            if (subtypeNameF != null) subtypeNameF.set(info, "");
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------- link properties

    private void installLinkPropertiesHooks(ClassLoader cl) {
        tryHook(cl, "android.net.LinkProperties", "getInterfaceName", chain -> {
            Object result = chain.proceed();
            return result instanceof String && isVpnInterface((String) result)
                    ? "wlan0" : result;
        });
        tryHook(cl, "android.net.LinkProperties", "toString", chain -> {
            Object result = chain.proceed();
            if (!(result instanceof String)) return result;
            String s = (String) result;
            for (String prefix : VPN_IF_PREFIXES) {
                s = s.replaceAll("\\b" + prefix + "\\d+\\b", "wlan0");
            }
            return s;
        });
    }

    private static void sanitizeLinkProperties(Object lp) {
        if (lp == null) return;
        try {
            Field ifF = findField(lp.getClass(), "mInterfaceName");
            if (ifF == null) return;
            Object name = ifF.get(lp);
            if (name instanceof String && isVpnInterface((String) name)) {
                ifF.set(lp, "wlan0");
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------- connectivity entry

    /** Sanitize objects as the scoped app receives them. */
    private void installConnectivityHooks(ClassLoader cl) {
        tryHook(cl, "android.net.ConnectivityManager", "getNetworkCapabilities", chain -> {
            Object result = chain.proceed();
            sanitizeCapabilities(result);
            return result;
        });
        tryHook(cl, "android.net.ConnectivityManager", "getLinkProperties", chain -> {
            Object result = chain.proceed();
            sanitizeLinkProperties(result);
            return result;
        });
        for (String method : new String[]{"getActiveNetworkInfo", "getNetworkInfo"}) {
            tryHook(cl, "android.net.ConnectivityManager", method, chain -> {
                Object result = chain.proceed();
                sanitizeNetworkInfo(result);
                return result;
            });
        }
        tryHook(cl, "android.net.ConnectivityManager", "getAllNetworkInfo", chain -> {
            Object result = chain.proceed();
            if (result instanceof Object[]) {
                for (Object info : (Object[]) result) sanitizeNetworkInfo(info);
            }
            return result;
        });
    }

    // ---------------------------------------------------- network interfaces

    private void installNetworkInterfaceHooks() {
        try {
            Method getInterfaces = NetworkInterface.class.getMethod("getNetworkInterfaces");
            hook(getInterfaces)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("bettbox.hidevpn.interfaces")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (!(result instanceof Enumeration)) return result;
                        List<NetworkInterface> kept = new ArrayList<>();
                        Enumeration<?> en = (Enumeration<?>) result;
                        while (en.hasMoreElements()) {
                            Object item = en.nextElement();
                            if (item instanceof NetworkInterface
                                    && !isVpnInterface(((NetworkInterface) item).getName())) {
                                kept.add((NetworkInterface) item);
                            }
                        }
                        return Collections.enumeration(kept);
                    });
            installedHooks++;

            Method getByName = NetworkInterface.class.getMethod("getByName", String.class);
            hook(getByName)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("bettbox.hidevpn.byname")
                    .intercept(chain -> chain.getArg(0) instanceof String
                            && isVpnInterface((String) chain.getArg(0))
                            ? null : chain.proceed());
            installedHooks++;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "NetworkInterface hooks failed", t);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static final String[] VPN_IF_PREFIXES = {
            "tun", "tap", "wg", "ppp", "ipsec", "utun", "xfrm", "l2tp", "pptp", "vpn", "gre",
    };

    static boolean isVpnInterface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.ROOT);
        for (String prefix : VPN_IF_PREFIXES) {
            if (n.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isVpnObject(Object obj) {
        return obj != null && obj.getClass().getSimpleName()
                .toLowerCase(Locale.ROOT).contains("vpn");
    }

    private void tryHook(ClassLoader cl, String className, String methodName,
                         XposedInterface.Hooker hooker) {
        try {
            Class<?> clazz = Class.forName(className, false, cl);
            for (Method m : clazz.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)
                        || Modifier.isAbstract(m.getModifiers())) {
                    continue;
                }
                m.setAccessible(true);
                hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("bettbox.hidevpn." + className + "." + methodName
                                + "." + m.getParameterCount())
                        .intercept(hooker);
                installedHooks++;
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "hook failed " + className + "." + methodName, t);
        }
    }

    private static Field findField(Class<?> clazz, String name) {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }
}
