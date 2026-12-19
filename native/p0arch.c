/* Minimal arm64-v8a marker library for p0glesbench.
 * Purpose: having lib/arm64-v8a/libp0arch.so in the APK makes Android
 * select arm64-v8a as the app's primary ABI; on an x86_64 guest with
 * libndk_translation this runs the app (including its framework EGL/GLES
 * calls) as a translated arm64 process. No libc / NDK dependency, no
 * headers needed (JNI only passes opaque pointers). */
typedef int jint;
typedef struct JNIEnv_ JNIEnv;
typedef void *jclass;

__attribute__((visibility("default")))
jint Java_com_p0_glesbench_MainActivity_nativeMagic(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    return 4242;
}