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
    static final long EXIT_TIMEOUT_MS = 2000;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Runnable pending;
    private static boolean waitingForInput;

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
        switch (Y2StartGate.SHARED.handOver()) {
        case Y2StartGate.NOW:
            afterExit.run();
            return;
        case Y2StartGate.AFTER_PREPARATION:
            /* Rockbox is getting ready to start: startCancelled() runs it
             * when its start thread gets there */
            Log.d(TAG, "waiting for Rockbox's start to be cancelled");
            pending = afterExit;
            return;
        }
        pending = afterExit;
        /* claimStart can precede button_init. Sending Stop in that window
         * would wait on the main looper and stall both screens. */
        if (!Y2BootProgress.SHARED.inputReady()) {
            waitingForInput = true;
            return;
        }
        requestExit();
    }

    /** A stuck startup can be abandoned for a fresh card process.
     * USB must still wait for claimStart and input before sharing storage. */
    static void exitForCard(final Runnable afterExit)
    {
        exitThen(afterExit);
        if (pending == afterExit && (waitingForInput || !Y2StartGate.SHARED.processUsed()))
            main.postDelayed(timeout, EXIT_TIMEOUT_MS);
    }

    static void inputAvailable()
    {
        main.post(new Runnable() {
            public void run() {
                if (waitingForInput) {
                    waitingForInput = false;
                    main.removeCallbacks(timeout);
                    requestExit();
                }
            }
        });
    }

    private static void requestExit()
    {
        Log.d(TAG, "asking Rockbox to exit");
        RockboxFramebuffer.nativeButtonHandler(KEYCODE_EXIT, true);
        RockboxFramebuffer.nativeButtonHandler(KEYCODE_EXIT, false);
        main.postDelayed(timeout, EXIT_TIMEOUT_MS);
    }

    /** RockboxService: Rockbox's main() returned because exitThen asked,
     * so the service must stay up (its onDestroy ends the process, and the
     * work with it) until that work calls endProcess. */
    static boolean handingOver() { return Y2StartGate.SHARED.handingOver(); }

    /** RockboxService: Rockbox's start was cancelled for a handover. */
    static void startCancelled()
    {
        main.post(new Runnable() {
            public void run() { runPending(); }
        });
    }

    /** RockboxService: Rockbox's main() returned. */
    static void rockboxExited()
    {
        main.post(new Runnable() {
            public void run() { runPending(); }
        });
    }

    private static void runPending()
    {
        waitingForInput = false;
        main.removeCallbacks(timeout);
        Runnable r = pending;
        pending = null;
        if (r != null)
            r.run();
    }

    /** A cancelled pre-start export read is still stuck. No native code
     * has run, but starting another worker here could race its writes. */
    static void abandonWorker()
    {
        if (!Y2StartGate.SHARED.occupied())
            Process.killProcess(Process.myPid());
    }

    static void endCardProcess()
    {
        if (!endProcess() && handingOver())
            Process.killProcess(Process.myPid()); // preparation timed out before claimStart
    }

    /** End the process so Android restarts Rockbox fresh; only needed once
     * Rockbox started, or its start was cancelled, in it. Returns false
     * when neither happened. */
    static boolean endProcess()
    {
        if (!Y2StartGate.SHARED.processUsed())
            return false;
        Log.d(TAG, "ending the process; Rockbox restarts fresh");
        Process.killProcess(Process.myPid());
        return true;
    }
}
