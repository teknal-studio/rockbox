/***************************************************************************
 *             __________               __   ___.                  
 *   Open      \______   \ ____   ____ |  | _\_ |__   _______  ___  
 *   Source     |       _//  _ \_/ ___\|  |/ /| __ \ /  _ \  \/  /  
 *   Jukebox    |    |   (  <_> )  \___|    < | \_\ (  <_> > <  <   
 *   Firmware   |____|_  /\____/ \___  >__|_ \|___  /\____/__/\_ \  
 *                     \/            \/     \/    \/            \/ 
 *
 * Copyright (C) 2010 by Thomas Martitz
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

#ifndef __SYSTEM_TARGET_H__
#define __SYSTEM_TARGET_H__

#include "kernel-unix.h"
#include "system-hosted.h"

 /* don't pull in jni.h for every user of this file, it should be only needed
  * within the target tree (if at all)
  * define this before #including system.h or system-target.h */
#ifdef _SYSTEM_WITH_JNI
#include <jni.h>
/*
 * discover the JNIEnv for this the calling thread in case it's not known */
extern JNIEnv* getJavaEnvironment(void);
#endif /* _SYSTEM_WITH_JNI */

#ifdef INNIOASIS_Y2
bool y2_card_lost(void);
bool y2_card_present(void);
bool y2_catalog_ready(void);
bool y2_reset_database(void);
bool y2_card_return_to_root(void);
bool y2_card_database_clean(void);
bool y2_card_session_only(void);
void y2_card_root_reached(void);

/* Shared with Y2BootProgress. INPUT permits attaching the surface, while
 * PRESENT permits a successfully posted player frame to end startup. */
enum {
    Y2_BOOT_INPUT = 1,
    Y2_BOOT_SETTINGS = 2,
    Y2_BOOT_DATABASE = 3,
    Y2_BOOT_STEP = 4,
    Y2_BOOT_PLAYLISTS = 5,
    Y2_BOOT_AUDIO = 6,
    Y2_BOOT_THEME = 7,
    Y2_BOOT_DONE = 8,
    Y2_BOOT_OPEN = 9,
    Y2_BOOT_PRESENT = 10,
};
void y2_boot_event(int event, int value, int total);
bool y2_boot_opening(void);
bool y2_boot_present(void);
void y2_boot_plugin(bool active);
#ifdef _SYSTEM_WITH_JNI
void y2_lcd_redraw(JNIEnv *env);
#endif
#endif

#endif /* __SYSTEM_TARGET_H__ */

/* facility function to check/wait for rockbox being ready, to be used
 * by java calls into native that depend on Rockbox structures such as
 * initialized kernel. */
bool is_rockbox_ready(void);
void wait_rockbox_ready(void);
void set_rockbox_ready(void);

#define NEED_GENERIC_BYTESWAPS
