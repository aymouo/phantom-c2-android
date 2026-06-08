#include "sentinel.h"
#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <fcntl.h>
#include <dirent.h>
#include <vector>
#include <string>

#define LOG_TAG "SentinelNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

// ============================================================
// 1. DEBUGGER DETECTION
// ============================================================

static int readTracerPid() {
    FILE *fp = fopen("/proc/self/status", "r");
    if (!fp) return -1;

    char line[256];
    int pid = 0;
    while (fgets(line, sizeof(line), fp)) {
        if (strncmp(line, "TracerPid:", 10) == 0) {
            pid = atoi(line + 10);
            break;
        }
    }
    fclose(fp);
    return pid;
}

static bool ptraceAntiDebug() {
    pid_t pid = fork();
    if (pid == 0) {
        // Only one PTRACE_TRACEME allowed per process — second would always fail
        if (ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) == -1)
            _exit(1);
        _exit(0);
    } else if (pid > 0) {
        int status;
        waitpid(pid, &status, 0);
        return WIFEXITED(status) && WEXITSTATUS(status) == 1;
    }
    return false;
}

// ============================================================
// 2. EMULATOR DETECTION
// ============================================================

static bool fileExists(const char *path) {
    FILE *fp = fopen(path, "r");
    if (fp) { fclose(fp); return true; }
    return false;
}

static bool isEmulator() {
    // QEMU-specific files
    const char *emuFiles[] = {
        "/system/lib/libc_malloc_debug_qemu.so",
        "/system/lib64/libc_malloc_debug_qemu.so",
        "/system/bin/qemu-props",
        "/dev/socket/qemud",
        "/proc/net/qemud"
    };
    for (auto &f : emuFiles) {
        if (fileExists(f)) return true;
    }

    // Check for QEMU in /proc/tty/drivers
    FILE *fp = fopen("/proc/tty/drivers", "r");
    if (fp) {
        char line[256];
        while (fgets(line, sizeof(line), fp)) {
            if (strstr(line, "qemu") || strstr(line, "goldfish")) {
                fclose(fp);
                return true;
            }
        }
        fclose(fp);
    }

    // Check for Genymotion
    if (fileExists("/sys/class/misc/umts_real"))
        return true;

    // Check for virtual network interfaces
    fp = fopen("/proc/net/route", "r");
    if (fp) {
        char line[256];
        bool hasRealIface = false;
        fgets(line, sizeof(line), fp); // skip header
        while (fgets(line, sizeof(line), fp)) {
            if (strstr(line, "eth0") || strstr(line, "wlan0") ||
                strstr(line, "rmnet") || strstr(line, "ccmni")) {
                hasRealIface = true;
                break;
            }
        }
        fclose(fp);
        if (!hasRealIface) return true;
    }

    return false;
}

// ============================================================
// 3. ROOT DETECTION
// ============================================================

static bool isRooted() {
    const char *suPaths[] = {
        "/system/bin/su", "/system/xbin/su", "/system/app/Superuser.apk",
        "/sbin/su", "/data/local/xbin/su", "/data/local/bin/su",
        "/data/local/su", "/system/sd/xbin/su", "/su/bin/su",
        "/system/bin/magisk", "/data/adb/magisk"
    };
    for (auto &p : suPaths) {
        if (fileExists(p)) return true;
    }

    // Check for magisk in /proc/self/maps
    FILE *fp = fopen("/proc/self/maps", "r");
    if (fp) {
        char line[512];
        while (fgets(line, sizeof(line), fp)) {
            if (strstr(line, "magisk") || strstr(line, "supolicy")) {
                fclose(fp);
                return true;
            }
        }
        fclose(fp);
    }

    return false;
}

// ============================================================
// 4. HOOK DETECTION (Xposed / Frida)
// ============================================================

static bool isHooked() {
    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) return false;

    char line[512];
    const char *hookLibs[] = {
        "frida", "xposed", "substrate", "cydia", "librat", "libinject",
        "libfrida", "gadget", "libriru", "libwhale", "libnativebridge"
    };

    while (fgets(line, sizeof(line), fp)) {
        for (auto &lib : hookLibs) {
            if (strstr(line, lib)) {
                fclose(fp);
                return true;
            }
        }
    }
    fclose(fp);
    return false;
}

// ============================================================
// JNI EXPORTS
// ============================================================

JNIEXPORT jint JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeGetTracerPid(JNIEnv *env, jobject thiz) {
    return readTracerPid();
}

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsEmulator(JNIEnv *env, jobject thiz) {
    return isEmulator() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsRooted(JNIEnv *env, jobject thiz) {
    return isRooted() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsHooked(JNIEnv *env, jobject thiz) {
    return isHooked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_android_security_services_security_SecureWipe_nativeWipeBuffer(JNIEnv *env, jclass clazz,
    jbyteArray buffer, jint length) {
    jbyte *bytes = env->GetByteArrayElements(buffer, nullptr);
    if (bytes) {
        // Secure wipe: fill from urandom then zero
        FILE *urand = fopen("/dev/urandom", "r");
        if (urand) {
            size_t n = fread(bytes, 1, length, urand);
            (void)n;
            fclose(urand);
        } else {
            for (int i = 0; i < length; i++)
                bytes[i] = static_cast<jbyte>((i * 251 + 137) & 0xFF);
        }
        __asm__ __volatile__("" : : "r"(bytes) : "memory");
        memset(bytes, 0, length);
        __asm__ __volatile__("" : : "r"(bytes) : "memory");
        env->ReleaseByteArrayElements(buffer, bytes, JNI_COMMIT);
    }
}
