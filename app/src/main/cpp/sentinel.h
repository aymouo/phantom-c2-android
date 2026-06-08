#ifndef SENTINEL_H
#define SENTINEL_H

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT jint JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeGetTracerPid(JNIEnv *env, jobject thiz);

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsEmulator(JNIEnv *env, jobject thiz);

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsRooted(JNIEnv *env, jobject thiz);

JNIEXPORT jboolean JNICALL
Java_com_android_security_services_security_SentinelEngine_nativeIsHooked(JNIEnv *env, jobject thiz);

JNIEXPORT void JNICALL
Java_com_android_security_services_security_SecureWipe_nativeWipeBuffer(JNIEnv *env, jclass clazz,
    jbyteArray buffer, jint length);

#ifdef __cplusplus
}
#endif

#endif // SENTINEL_H
