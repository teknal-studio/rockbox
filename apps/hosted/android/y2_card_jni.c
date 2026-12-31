/* Y2 database bridge. SPDX-License-Identifier: GPL-2.0-or-later */
#include <jni.h>
#include "y2_card.h"

static JavaVM *vm;
static jclass monitor;
static jmethodID changed;

/* The worker is a Rockbox thread. Never borrow the main thread's JNIEnv. */
void y2_card_notify(void)
{
    if (!monitor || !changed)
        return;
    JNIEnv *env;
    bool attach = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_2) == JNI_EDETACHED;
    if (attach && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK)
        return;
    (*env)->CallStaticVoidMethod(env, monitor, changed);
    if (attach)
        (*vm)->DetachCurrentThread(vm);
}

JNIEXPORT void JNICALL Java_org_rockbox_Y2CardMonitor_nativeCardState(
    JNIEnv *env, jclass cls, jlong generation, jboolean mounted, jstring dir)
{
    if (!mounted) {
        y2_card_mount(generation, false, NULL);
        return;
    }
    /* Process-lifetime reference. The app runs main only once per process. */
    if (!monitor) {
        (*env)->GetJavaVM(env, &vm);
        monitor = (*env)->NewGlobalRef(env, cls);
        changed = (*env)->GetStaticMethodID(env, cls, "changed", "()V");
    }
    const char *path = (*env)->GetStringUTFChars(env, dir, NULL);
    if (path) {
        y2_card_mount(generation, true, path);
        (*env)->ReleaseStringUTFChars(env, dir, path);
    }
}

JNIEXPORT void JNICALL Java_org_rockbox_Y2CardMonitor_nativeDatabaseStatus(
    JNIEnv *env, jclass cls, jlongArray out)
{
    (void)cls;
    struct y2_status s;
    y2_card_state(&s);
    jlong fields[] = {s.mount, s.attempt, s.phase, s.tracks, s.step, s.maximum, s.reopen};
    (*env)->SetLongArrayRegion(env, out, 0, 7, fields);
}

JNIEXPORT jboolean JNICALL Java_org_rockbox_Y2CardMonitor_nativeBusy(
    JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return y2_card_busy();
}
