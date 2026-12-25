#include <jni.h>
#include <errno.h>
#include <ifaddrs.h>
#include <stdio.h>
#include <string.h>

JNIEXPORT jobjectArray JNICALL
Java_io_github_hhhmb763collab_hidevpnprobe_MainActivity_nativeGetIfAddrs(
        JNIEnv *env, jclass clazz) {
    (void) clazz;
    struct ifaddrs *ifaddr = NULL;
    if (getifaddrs(&ifaddr) != 0) {
        jclass stringClass = (*env)->FindClass(env, "java/lang/String");
        if (stringClass == NULL) return NULL;
        jobjectArray result = (*env)->NewObjectArray(env, 1, stringClass, NULL);
        if (result == NULL) return NULL;
        char message[160];
        snprintf(message, sizeof(message), "<getifaddrs failed: errno=%d %s>",
                 errno, strerror(errno));
        jstring value = (*env)->NewStringUTF(env, message);
        if (value != NULL) {
            (*env)->SetObjectArrayElement(env, result, 0, value);
            (*env)->DeleteLocalRef(env, value);
        }
        return result;
    }

    int count = 0;
    for (struct ifaddrs *ifa = ifaddr; ifa != NULL; ifa = ifa->ifa_next) {
        count++;
    }

    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (stringClass == NULL) {
        freeifaddrs(ifaddr);
        return NULL;
    }
    jobjectArray result = (*env)->NewObjectArray(env, count, stringClass, NULL);
    if (result == NULL) {
        freeifaddrs(ifaddr);
        return NULL;
    }

    int index = 0;
    for (struct ifaddrs *ifa = ifaddr; ifa != NULL; ifa = ifa->ifa_next) {
        const char *name = ifa->ifa_name != NULL ? ifa->ifa_name : "";
        jstring value = (*env)->NewStringUTF(env, name);
        if (value != NULL) {
            (*env)->SetObjectArrayElement(env, result, index, value);
            (*env)->DeleteLocalRef(env, value);
        }
        index++;
    }

    freeifaddrs(ifaddr);
    return result;
}
