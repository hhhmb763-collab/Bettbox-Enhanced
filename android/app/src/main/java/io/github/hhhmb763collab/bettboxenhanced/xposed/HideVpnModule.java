package io.github.hhhmb763collab.bettboxenhanced.xposed;

import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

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
 * A small native library also hooks common JNI/native interface
 * enumeration paths (getifaddrs, if_nameindex, if_nametoindex,
 * if_indextoname and ioctl(SIOCGIFCONF)).  Direct /proc, /sys, DNS and
 * proxy reads remain outside this module's coverage.
 *
 * This only affects detection inside scoped apps. Routing, the VPN
 * itself and unscoped apps are untouched.  In root transparent-proxy
 * mode there is no VPN at all, so scoped apps see no VPN either way.
 */
public class HideVpnModule extends XposedModule {

    private static final String TAG = "BettboxHideVpn";

    private static final int TRANSPORT_WIFI = 1;
    private static final int TRANSPORT_VPN = 4;
    private static final int NET_CAPABILITY_NOT_VPN = 15;
    private static final int TYPE_WIFI = 1;
    private static final int TYPE_VPN = 17;
    private static final int NATIVE_HOOK_COUNT = 5;

    private int installedHooks;
    private boolean nativeLibraryLoaded;
    private int nativeHookCount = -1;

    private static native int nativeEnsureHooks();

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
        loadNativeHooks(pkg);
        installCapabilitiesHooks(cl);
        installNetworkInfoHooks(cl);
        installLinkPropertiesHooks(cl);
        installConnectivityHooks(cl);
        installCallbackHooks(cl);
        installNetworkInterfaceHooks();
        installSettingsHooks(cl);
        log(Log.INFO, TAG, "hide-vpn hooks in " + pkg + " count=" + installedHooks);
    }

    /**
     * Loads the native interface hooks from this module APK.  The first
     * lookup works when LSPosed exposes the module libraries through the
     * injected class loader; the fallback uses the module's own
     * nativeLibraryDir when the target app does not see that path.
     * This runs once in every injected target process, so multiple
     * scoped apps each get their own in-process hooks.
     */
    private void loadNativeHooks(String pkg) {
        Throwable loadError = null;
        try {
            System.loadLibrary("bettboxhidevpn");
            nativeLibraryLoaded = true;
        } catch (Throwable first) {
            loadError = first;
            try {
                ApplicationInfo info = getModuleApplicationInfo();
                String nativeDir = info == null ? null : info.nativeLibraryDir;
                if (nativeDir != null) {
                    File library = new File(nativeDir, "libbettboxhidevpn.so");
                    if (library.isFile()) {
                        System.load(library.getAbsolutePath());
                        nativeLibraryLoaded = true;
                    }
                }
            } catch (Throwable fallback) {
                log(Log.WARN, TAG, "native JNI hook fallback failed for " + pkg, fallback);
            }
        }
        if (!nativeLibraryLoaded) {
            log(Log.WARN, TAG, "native JNI hook library not loaded for " + pkg, loadError);
            return;
        }
        reportNativeHookState(pkg);
    }

    /**
     * A successful System.loadLibrary() only proves the .so was mapped.  The
     * framework must have entered native_init for the libc hooks to exist, so
     * ask the library itself for the exact installed count.
     */
    private int reportNativeHookState(String pkg) {
        try {
            int count = nativeEnsureHooks();
            nativeHookCount = count;
            if (count == NATIVE_HOOK_COUNT) {
                log(Log.INFO, TAG, "native hooks ready (" + count + "/"
                        + NATIVE_HOOK_COUNT + ") for " + pkg);
            } else if (count >= 0) {
                log(Log.WARN, TAG, "native hooks incomplete (" + count + "/"
                        + NATIVE_HOOK_COUNT + ") for " + pkg);
            } else {
                log(Log.WARN, TAG,
                        "native library loaded but LSPosed native_init did not run for " + pkg);
            }
            return count;
        } catch (Throwable t) {
            nativeHookCount = -1;
            log(Log.WARN, TAG,
                    "native library loaded but hook status check failed for " + pkg, t);
            return -1;
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!param.isFirstPackage() || !nativeLibraryLoaded
                || nativeHookCount >= NATIVE_HOOK_COUNT) {
            return;
        }
        reportNativeHookState(param.getPackageName());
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
        tryHook(cl, "android.net.NetworkCapabilities", "getUnderlyingNetworks", chain -> null);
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
            Field underlyingF = findField(nc.getClass(), "mUnderlyingNetworks");
            if (underlyingF != null) underlyingF.set(nc, null);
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
            if (!(name instanceof String) || !isVpnInterface((String) name)) return;
            ifF.set(lp, "wlan0");
            Field mtuF = findField(lp.getClass(), "mMtu");
            if (mtuF != null) mtuF.setInt(lp, 1500);
            // Drop VPN link addresses (198.51.100.x / fdfe:dcba:...) and
            // routes bound to the VPN interface.
            Field addrF = findField(lp.getClass(), "mLinkAddresses");
            if (addrF != null && addrF.get(lp) instanceof List) {
                List<Object> kept = new ArrayList<>();
                for (Object la : (List<?>) addrF.get(lp)) {
                    String text = String.valueOf(la);
                    if (!text.contains("198.51.100.") && !text.contains("fdfe:dcba")) {
                        kept.add(la);
                    }
                }
                addrF.set(lp, kept);
            }
            Field routesF = findField(lp.getClass(), "mRoutes");
            if (routesF != null && routesF.get(lp) instanceof List) {
                List<Object> kept = new ArrayList<>();
                for (Object route : (List<?>) routesF.get(lp)) {
                    String text = String.valueOf(route).toLowerCase(Locale.ROOT);
                    boolean vpnRoute = false;
                    for (String prefix : VPN_IF_PREFIXES) {
                        if (text.contains(prefix)) { vpnRoute = true; break; }
                    }
                    if (!vpnRoute) kept.add(route);
                }
                routesF.set(lp, kept);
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

    // ------------------------------------------------------- network callbacks

    private final Map<Object, Object> callbackWrappers = new WeakHashMap<>();

    /** Wrap app NetworkCallbacks so capabilities/link properties pushed
     *  by the system are sanitized before the app sees them. */
    private void installCallbackHooks(ClassLoader cl) {
        for (String method : new String[]{
                "registerNetworkCallback", "registerDefaultNetworkCallback"}) {
            tryHook(cl, "android.net.ConnectivityManager", method, chain -> {
                List<Object> args = new ArrayList<>(chain.getArgs());
                for (int i = 0; i < args.size(); i++) {
                    Object arg = args.get(i);
                    if (arg instanceof ConnectivityManager.NetworkCallback
                            && !(arg instanceof SanitizingCallback)) {
                        Object wrapper = callbackWrappers.get(arg);
                        if (wrapper == null) {
                            wrapper = new SanitizingCallback(
                                    (ConnectivityManager.NetworkCallback) arg);
                            callbackWrappers.put(arg, wrapper);
                        }
                        args.set(i, wrapper);
                    }
                }
                return chain.proceed(args.toArray());
            });
        }
        tryHook(cl, "android.net.ConnectivityManager", "unregisterNetworkCallback",
                chain -> {
                    List<Object> args = new ArrayList<>(chain.getArgs());
                    for (int i = 0; i < args.size(); i++) {
                        Object wrapper = callbackWrappers.get(args.get(i));
                        if (wrapper != null) args.set(i, wrapper);
                    }
                    return chain.proceed(args.toArray());
                });
    }

    private static final class SanitizingCallback
            extends ConnectivityManager.NetworkCallback {
        private final ConnectivityManager.NetworkCallback delegate;

        SanitizingCallback(ConnectivityManager.NetworkCallback delegate) {
            this.delegate = delegate;
        }

        @Override public void onAvailable(Network network) {
            delegate.onAvailable(network);
        }

        @Override public void onLosing(Network network, int maxMsToLive) {
            delegate.onLosing(network, maxMsToLive);
        }

        @Override public void onLost(Network network) {
            delegate.onLost(network);
        }

        @Override public void onUnavailable() {
            delegate.onUnavailable();
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
            sanitizeCapabilities(nc);
            delegate.onCapabilitiesChanged(network, nc);
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
            sanitizeLinkProperties(lp);
            delegate.onLinkPropertiesChanged(network, lp);
        }

        @Override
        public void onBlockedStatusChanged(Network network, boolean blocked) {
            delegate.onBlockedStatusChanged(network, blocked);
        }
    }

    // ------------------------------------------------------------- settings

    /** Settings keys that name the always-on VPN app/package. */
    private void installSettingsHooks(ClassLoader cl) {
        for (String cls : new String[]{
                "android.provider.Settings$Secure",
                "android.provider.Settings$Global",
                "android.provider.Settings$System"}) {
            tryHook(cl, cls, "getString", chain -> {
                Object key = chain.getArgs().size() > 1 ? chain.getArg(1) : null;
                if (key instanceof String
                        && ((String) key).toLowerCase(Locale.ROOT).contains("vpn")) {
                    return null;
                }
                return chain.proceed();
            });
        }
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

            for (String name : new String[]{"getByIndex", "getByInetAddress"}) {
                for (Method m : NetworkInterface.class.getMethods()) {
                    if (!m.getName().equals(name)) continue;
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("bettbox.hidevpn." + name)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                return result instanceof NetworkInterface
                                        && isVpnInterface(
                                                ((NetworkInterface) result).getName())
                                        ? null : result;
                            });
                    installedHooks++;
                }
            }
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
