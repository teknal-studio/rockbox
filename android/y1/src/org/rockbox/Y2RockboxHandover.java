/***************************************************************************
 *             __________               __   ___.
 *   Open      \______   \ ____   ____ |  | _\_ |__   _______  ___
 *   Source     |       _//  _ \_/ ___\|  |/ /| __ \ /  _ \  \/  /
 *   Jukebox    |    |   (  <_> )  \___|    < | \_\ (  <_> > <  <
 *   Firmware   |____|_  /\____/ \___  >__|_ \|___  /\____/__/\_ \
 *                     \/            \/     \/    \/            \/
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 ****************************************************************************/

package org.rockbox;

import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

/**
 * Innioasis Y2: Rockbox steps aside for work it can't run alongside (USB
 * disk mode, the playlist sync), then starts fresh.
 *
 * exitThen() has Rockbox's core exit cleanly (SYS_REBOOT through the Y2's
 * native Stop key: settings and resume point saved, main() returns), then
 * runs the work. Rockbox's native state can't start twice in one process,
 * so afterwards endProcess() ends the process and Android restarts Rockbox,
 * the home app.
 */
final class Y2RockboxHandover
{
    private static final String TAG = "Y2RockboxHandover";
    /* the Y2 has no Stop key; its native code exits Rockbox on this one
     * (buttonHandler in button-innioasis-y1.c) */
    private static final int KEYCODE_EXIT = android.view.KeyEvent.KEYCODE_MEDIA_STOP;
    /* go on anyway if Rockbox hasn't exited by then: it exits within half a
     * second or not at all */
    private static final long EXIT_TIMEOUT_MS = 2000;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Runnable pending;
    /* Rockbox was asked to step aside; whoever asked ends the process */
    private static volatile boolean handingOver = false;

    private static final Runnable timeout = new Runnable() {
        public void run() {
            Log.w(TAG, "Rockbox didn't exit in time, going on anyway");
            runPending();
        }
    };

    /** On the main thread: have Rockbox's core exit if it runs, then run
     * afterExit on the main thread. */
    static void exitThen(Runnable afterExit)
    {
        if (!RockboxService.nativeRunning) {
            afterExit.run();
            return;
        }
        pending = afterExit;
        handingOver = true;
        Log.d(TAG, "asking Rockbox to exit");
        RockboxFramebuffer.buttonHandler(KEYCODE_EXIT, true);
        RockboxFramebuffer.buttonHandler(KEYCODE_EXIT, false);
        main.postDelayed(timeout, EXIT_TIMEOUT_MS);
    }

    /** RockboxService: Rockbox's main() returned because exitThen asked,
     * so the service must stay up (its onDestroy ends the process, and the
     * work with it) until that work calls endProcess. */
    static boolean handingOver() { return handingOver; }

    /** RockboxService: Rockbox's main() returned. */
    static void rockboxExited()
    {
        main.post(new Runnable() {
            public void run() { runPending(); }
        });
    }

    private static void runPending()
    {
        main.removeCallbacks(timeout);
        Runnable r = pending;
        pending = null;
        if (r != null)
            r.run();
    }

    /** End the process so Android restarts Rockbox fresh; only needed once
     * Rockbox's core has run in it. Returns false when it didn't. */
    static boolean endProcess()
    {
        if (!RockboxService.nativeStarted)
            return false;
        Log.d(TAG, "ending the process; Rockbox restarts fresh");
        Process.killProcess(Process.myPid());
        return true;
    }
}
