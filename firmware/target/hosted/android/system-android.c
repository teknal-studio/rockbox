/***************************************************************************
 *             __________               __   ___.
 *   Open      \______   \ ____   ____ |  | _\_ |__   _______  ___
 *   Source     |       _//  _ \_/ ___\|  |/ /| __ \ /  _ \  \/  /
 *   Jukebox    |    |   (  <_> )  \___|    < | \_\ (  <_> > <  <
 *   Firmware   |____|_  /\____/ \___  >__|_ \|___  /\____/__/\_ \
 *                     \/            \/     \/    \/            \/
 *
 * Copyright (c) 2010 Thomas Martitz
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * This software is distributed on an "AS IS" basis, WITHOUT WARRANTY OF ANY
 * KIND, either express or implied.
 *
 ****************************************************************************/


#include <setjmp.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>
#include "config.h"
#include "system.h"
#include "power.h"
#include "button.h"
#ifdef INNIOASIS_Y2
#include "audio.h"
#endif


/* global fields for use with various JNI calls */
static JavaVM *vm_ptr;
JNIEnv *env_ptr;
jobject RockboxService_instance;
jclass  RockboxService_class;

uintptr_t *stackbegin;
uintptr_t *stackend;

extern int main(void);
extern void telephony_init_device(void);

void system_exception_wait(void)
{
    intptr_t dummy = 0;
#ifdef INNIOASIS_Y1
    while(button_read_device(&dummy) != BUTTON_MENU);
#else
    while(button_read_device(&dummy) != BUTTON_BACK);
#endif
}

void system_reboot(void)
{
    power_off();
}

/* this is used to return from the entry point of the native library. */
static jmp_buf poweroff_buf;
void power_off(void)
{
    longjmp(poweroff_buf, 1);
}

void system_init(void)
{
    /* no better place yet */
#ifndef INNIOASIS_Y1
    telephony_init_device();
#endif
}

int hostfs_init(void)
{
    /* stub */
    return 0;
}

int hostfs_flush(void)
{
    sync();
    return 0;
}

JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void* reserved)
{
    (void)reserved;
    vm_ptr = vm;

    return JNI_VERSION_1_2;
}

JNIEnv* getJavaEnvironment(void)
{
    JNIEnv* env;
    (*vm_ptr)->GetEnv(vm_ptr, (void**) &env, JNI_VERSION_1_2);
    return env;
}

#ifdef INNIOASIS_Y2
/* Only the Android receiver writes lost, and it never clears in this
 * process. The remaining state is fixed before starting native threads. */
static int card_invalid;
static bool card_present, catalog_ready, reset_database, return_to_root, session_only;

JNIEXPORT void JNICALL
Java_org_rockbox_RockboxService_initCard(JNIEnv *env, jclass cls,
        jboolean present, jboolean catalog, jboolean reset, jboolean root, jboolean temporary)
{
    (void)env;
    (void)cls;
    card_present = present;
    catalog_ready = catalog;
    reset_database = reset;
    return_to_root = root;
    session_only = temporary;
}

JNIEXPORT void JNICALL
Java_org_rockbox_RockboxService_invalidateCard(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    if (!__atomic_exchange_n(&card_invalid, 1, __ATOMIC_ACQ_REL))
        audio_y2_request_card_stop();
}

bool y2_card_lost(void) { return __atomic_load_n(&card_invalid, __ATOMIC_ACQUIRE); }
bool y2_card_present(void) { return card_present && !y2_card_lost(); }
bool y2_catalog_ready(void) { return catalog_ready && y2_card_present(); }
bool y2_reset_database(void) { return reset_database; }
bool y2_card_return_to_root(void) { return return_to_root; }
bool y2_card_session_only(void) { return session_only; }

/* Only called on the thread which entered native main. */
bool y2_card_database_clean(void)
{
    JNIEnv *env = env_ptr;
    jmethodID clean = (*env)->GetMethodID(env, RockboxService_class,
                                          "cardDatabaseClean", "()Z");
    bool ok = clean && (*env)->CallBooleanMethod(env, RockboxService_instance, clean);
    if ((*env)->ExceptionCheck(env))
    {
        (*env)->ExceptionClear(env);
        return false;
    }
    return ok;
}

void y2_card_root_reached(void)
{
    if (!return_to_root || y2_card_lost()) return;
    return_to_root = false;
    JNIEnv *env = env_ptr;
    jmethodID reached = (*env)->GetMethodID(env, RockboxService_class,
                                            "cardRootReached", "()V");
    if (reached) (*env)->CallVoidMethod(env, RockboxService_instance, reached);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static jmethodID boot_event;
static pthread_t boot_thread;
static bool opening;

void y2_boot_event(int event, int value, int total)
{
    /* The service and env_ptr belong to this call of native main. */
    if (!pthread_equal(pthread_self(), boot_thread))
        return;
    JNIEnv *env = env_ptr;
    if ((*env)->ExceptionCheck(env))
        return;
    if (event == Y2_BOOT_INPUT)
        boot_event = (*env)->GetMethodID(env, RockboxService_class,
                                         "onY2BootEvent", "(III)V");
    else if (!boot_event)
        return;

    if (boot_event)
        (*env)->CallVoidMethod(env, RockboxService_instance, boot_event,
                               event, value, total);
    if (!boot_event || (*env)->ExceptionCheck(env))
    {
        /* Input is already safe. Let the activity show the normal player
         * even if the optional progress callback failed. */
        (*env)->ExceptionClear(env);
        boot_event = NULL;
        jmethodID fallback = (*env)->GetMethodID(env, RockboxService_class,
                                                  "onY2BootUnavailable", "()V");
        if (fallback)
            (*env)->CallVoidMethod(env, RockboxService_instance, fallback);
        if ((*env)->ExceptionCheck(env))
            (*env)->ExceptionClear(env);
        return;
    }
    if (event == Y2_BOOT_OPEN)
        opening = true;
}

bool y2_boot_opening(void)
{
    return pthread_equal(pthread_self(), boot_thread) && opening;
}

bool y2_boot_present(void)
{
    if (!y2_boot_opening())
        return false;
    opening = false;
    y2_boot_event(Y2_BOOT_PRESENT, 0, 0);
    return true;
}
#endif

/* this is the entry point of the android app initially called by jni */
JNIEXPORT void JNICALL
Java_org_rockbox_RockboxService_main(JNIEnv *env, jobject this)
{
    /* hack!!! we can't have a valid stack pointer otherwise.
     * but we don't really need it anyway, thread.c only needs it
     * for overflow detection which doesn't apply for the main thread
     * (it's managed by the OS) */

    volatile uintptr_t stack = 0;
    stackbegin = stackend = (uintptr_t*) &stack;
    /* setup a jmp_buf to come back later in case of exit */
    if (setjmp(poweroff_buf) == 0)
    {
        env_ptr = env;

        RockboxService_instance = this;
        RockboxService_class = (*env)->GetObjectClass(env, this);
#ifdef INNIOASIS_Y2
        boot_thread = pthread_self();
#endif

        main();
    }
    /* simply return here. this will allow the VM to clean up objects and do
     * garbage collection */
}


/* below is the facility for external (from other java threads) to safely call
 * into our snative code. When extracting rockbox.zip the main function is
 * called only after extraction. This delay can be accounted for by calling
 * wait_rockbox_ready(). This does not return until the critical parts of Rockbox
 * can be considered up and running. */
static pthread_cond_t btn_cond = PTHREAD_COND_INITIALIZER;
static pthread_mutex_t btn_mtx = PTHREAD_MUTEX_INITIALIZER;
static bool initialized;

bool is_rockbox_ready(void)
{
    /* don't bother with mutexes for this */
    return initialized;
}

void wait_rockbox_ready(void)
{
    pthread_mutex_lock(&btn_mtx);

    if (!initialized)
        pthread_cond_wait(&btn_cond, &btn_mtx);

    pthread_mutex_unlock(&btn_mtx);
}

void set_rockbox_ready(void)
{
    pthread_mutex_lock(&btn_mtx);

    initialized = true;
    /* now ready. signal all waiters */
    pthread_cond_broadcast(&btn_cond);

    pthread_mutex_unlock(&btn_mtx);
}
