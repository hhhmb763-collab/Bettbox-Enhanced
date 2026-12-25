#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <ifaddrs.h>
#include <jni.h>
#include <linux/sockios.h>
#include <net/if.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/ioctl.h>

#define LOG_TAG "BettboxHideVpnNative"
#define ARRAY_LEN(a) (sizeof(a) / sizeof((a)[0]))

typedef int (*HookFunType)(void *func, void *replace, void **backup);
typedef int (*UnhookFunType)(void *func);
typedef void (*NativeOnModuleLoaded)(const char *name, void *handle);

typedef struct {
    uint32_t version;
    HookFunType hook_func;
    UnhookFunType unhook_func;
} NativeAPIEntries;

static HookFunType g_hook_func = NULL;
static int (*g_orig_getifaddrs)(struct ifaddrs **) = NULL;
static void (*g_orig_freeifaddrs)(struct ifaddrs *) = NULL;
static unsigned int (*g_orig_if_nametoindex)(const char *) = NULL;
static char *(*g_orig_if_indextoname)(unsigned int, char *) = NULL;
static struct if_nameindex *(*g_orig_if_nameindex)(void) = NULL;
static int (*g_orig_ioctl)(int, int, ...) = NULL;
static volatile int g_native_init_called = 0;
static volatile unsigned int g_installed_mask = 0;

enum {
    HOOK_GETIFADDRS = 0,
    HOOK_IF_NAMEINDEX = 1,
    HOOK_IF_NAMETOINDEX = 2,
    HOOK_IF_INDEXTONAME = 3,
    HOOK_IOCTL = 4,
    HOOK_COUNT = 5,
};

static const char *const kVpnPrefixes[] = {
        "tun", "tap", "wg", "ppp", "ipsec", "utun", "xfrm", "l2tp", "pptp", "vpn", "gre",
};

static int is_vpn_interface(const char *name) {
    if (name == NULL) return 0;
    for (size_t i = 0; i < ARRAY_LEN(kVpnPrefixes); ++i) {
        const char *prefix = kVpnPrefixes[i];
        if (strncasecmp(name, prefix, strlen(prefix)) == 0) return 1;
    }
    return 0;
}

static void *resolve_symbol(const char *name) {
    void *symbol = dlsym(RTLD_DEFAULT, name);
    if (symbol == NULL) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "missing symbol: %s", name);
    }
    return symbol;
}

static int install_hook(const char *symbol, void *replacement, void **backup) {
    void *target = resolve_symbol(symbol);
    if (target == NULL) return -1;
    int result = g_hook_func(target, replacement, backup);
    if (result != 0) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG,
                            "hook failed: %s (%d)", symbol, result);
    }
    return result;
}

/*
 * getifaddrs() returns separately allocated nodes on Android and
 * freeifaddrs() frees each node.  Unlink VPN nodes, then free that
 * detached chain with the real freeifaddrs() so callers still own and
 * free the list they receive as usual.
 */
static void remove_vpn_ifaddrs(struct ifaddrs **list) {
    struct ifaddrs *removed = NULL;
    struct ifaddrs **link = list;
    while (*link != NULL) {
        struct ifaddrs *entry = *link;
        if (is_vpn_interface(entry->ifa_name)) {
            *link = entry->ifa_next;
            entry->ifa_next = removed;
            removed = entry;
        } else {
            link = &entry->ifa_next;
        }
    }
    if (removed != NULL) {
        if (g_orig_freeifaddrs != NULL) {
            g_orig_freeifaddrs(removed);
        } else {
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG,
                                "freeifaddrs unavailable; leaked hidden nodes");
        }
    }
}

static int fake_getifaddrs(struct ifaddrs **list) {
    if (g_orig_getifaddrs == NULL) {
        errno = ENOSYS;
        return -1;
    }
    int result = g_orig_getifaddrs(list);
    if (result == 0 && list != NULL && *list != NULL) {
        remove_vpn_ifaddrs(list);
    }
    return result;
}

/*
 * bionic allocates the if_nameindex array with new[] and each name with
 * strdup/realloc-style storage, then frees names with free() and the
 * array with delete[].  Keep the original array and terminator layout so
 * the caller's if_freenameindex() still owns the allocation shape.
 */
static struct if_nameindex *fake_if_nameindex(void) {
    if (g_orig_if_nameindex == NULL) {
        errno = ENOSYS;
        return NULL;
    }
    struct if_nameindex *list = g_orig_if_nameindex();
    if (list == NULL) return NULL;

    size_t write = 0;
    for (size_t read = 0;
         list[read].if_index != 0 || list[read].if_name != NULL;
         ++read) {
        if (is_vpn_interface(list[read].if_name)) {
            free(list[read].if_name);
            continue;
        }
        if (write != read) list[write] = list[read];
        ++write;
    }
    list[write].if_index = 0;
    list[write].if_name = NULL;
    return list;
}

static unsigned int fake_if_nametoindex(const char *name) {
    if (is_vpn_interface(name)) {
        errno = ENXIO;
        return 0;
    }
    if (g_orig_if_nametoindex == NULL) {
        errno = ENOSYS;
        return 0;
    }
    return g_orig_if_nametoindex(name);
}

static char *fake_if_indextoname(unsigned int index, char *name) {
    if (g_orig_if_indextoname == NULL) {
        errno = ENOSYS;
        return NULL;
    }
    char *result = g_orig_if_indextoname(index, name);
    if (result != NULL && is_vpn_interface(result)) {
        if (result[0] != '\0') result[0] = '\0';
        errno = ENXIO;
        return NULL;
    }
    return result;
}

static int request_uses_ifr_name(int request) {
    switch (request) {
        case SIOCGIFFLAGS:
        case SIOCGIFADDR:
        case SIOCGIFDSTADDR:
        case SIOCGIFBRDADDR:
        case SIOCGIFNETMASK:
        case SIOCGIFMETRIC:
        case SIOCGIFMTU:
        case SIOCGIFHWADDR:
        case SIOCGIFINDEX:
        case SIOCGIFTXQLEN:
            return 1;
        default:
            return 0;
    }
}

static void remove_vpn_ifconf(struct ifconf *list) {
    if (list == NULL || list->ifc_req == NULL) return;
    int count = list->ifc_len / (int) sizeof(struct ifreq);
    struct ifreq *items = list->ifc_req;
    int write = 0;
    for (int read = 0; read < count; ++read) {
        if (is_vpn_interface(items[read].ifr_name)) continue;
        if (write != read) items[write] = items[read];
        ++write;
    }
    list->ifc_len = write * (int) sizeof(struct ifreq);
}

static int fake_ioctl(int fd, int request, ...) {
    va_list args;
    va_start(args, request);
    void *arg = va_arg(args, void *);
    va_end(args);

    if (g_orig_ioctl == NULL) {
        errno = ENOSYS;
        return -1;
    }
    if (arg != NULL && request_uses_ifr_name(request)
            && is_vpn_interface(((struct ifreq *) arg)->ifr_name)) {
        errno = ENXIO;
        return -1;
    }

    int result = g_orig_ioctl(fd, request, arg);
    if (result != 0 || arg == NULL) return result;

    if (request == SIOCGIFCONF) {
        remove_vpn_ifconf((struct ifconf *) arg);
    } else if (request == SIOCGIFNAME
            && is_vpn_interface(((struct ifreq *) arg)->ifr_name)) {
        ((struct ifreq *) arg)->ifr_name[0] = '\0';
        errno = ENXIO;
        return -1;
    }
    return result;
}

static int install_missing(const char *symbol, void *replacement,
                           void **backup, unsigned int bit) {
    if ((g_installed_mask & bit) != 0) return 1;
    if (install_hook(symbol, replacement, backup) != 0) return 0;
    g_installed_mask |= bit;
    return 1;
}

static int installed_hook_count(void) {
    int count = 0;
    for (int i = 0; i < HOOK_COUNT; ++i) {
        if ((g_installed_mask & (1u << i)) != 0) ++count;
    }
    return count;
}

static int ensure_hooks(void) {
    if (!g_native_init_called || g_hook_func == NULL) return -1;
    if (g_orig_freeifaddrs == NULL) {
        g_orig_freeifaddrs =
                (void (*)(struct ifaddrs *)) resolve_symbol("freeifaddrs");
    }

    install_missing("getifaddrs", (void *) fake_getifaddrs,
                    (void **) &g_orig_getifaddrs, 1u << HOOK_GETIFADDRS);
    install_missing("if_nameindex", (void *) fake_if_nameindex,
                    (void **) &g_orig_if_nameindex, 1u << HOOK_IF_NAMEINDEX);
    install_missing("if_nametoindex", (void *) fake_if_nametoindex,
                    (void **) &g_orig_if_nametoindex, 1u << HOOK_IF_NAMETOINDEX);
    install_missing("if_indextoname", (void *) fake_if_indextoname,
                    (void **) &g_orig_if_indextoname, 1u << HOOK_IF_INDEXTONAME);
    install_missing("ioctl", (void *) fake_ioctl,
                    (void **) &g_orig_ioctl, 1u << HOOK_IOCTL);
    return installed_hook_count();
}

JNIEXPORT jint JNICALL
Java_io_github_hhhmb763collab_bettboxenhanced_xposed_HideVpnModule_nativeEnsureHooks(
        JNIEnv *env, jclass type) {
    (void) env;
    (void) type;
    return ensure_hooks();
}

static void on_library_loaded(const char *name, void *handle) {
    (void) name;
    (void) handle;
}

__attribute__((visibility("default"), used))
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    if (entries == NULL || entries->hook_func == NULL) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "native_init missing hook API");
        return on_library_loaded;
    }

    g_hook_func = entries->hook_func;
    g_native_init_called = 1;
    int installed = ensure_hooks();
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG,
                        "native_init hooks: %d/%d", installed, HOOK_COUNT);
    return on_library_loaded;
}
