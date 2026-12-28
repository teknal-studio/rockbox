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
        Y2CardMonitor.suspend();
        pending = afterExit;
        switch (Y2StartGate.SHARED.handOver()) {
        case Y2StartGate.NOW:
            runPending();
            return;
        case Y2StartGate.AFTER_PREPARATION:
            /* Rockbox is getting ready to start: startCancelled() runs it
             * when its start thread gets there */
            Log.d(TAG, "waiting for Rockbox's start to be cancelled");
            return;
        }
        requestExit.run();
    }

    /* Rockbox rejects SYS_REBOOT during commit. Send the one exit key and
     * start its timeout only once the cancelled scan has closed its files. */
    private static final Runnable requestExit = new Runnable() {
        public void run() {
            if (pending == null) return;
            if (Y2CardMonitor.draining()) {
                main.postDelayed(this, 50);
                return;
            }
            Log.d(TAG, "asking Rockbox to exit");
            /* straight to the native side: Rockbox has claimed its start, so
             * its brief wait for the core ends, even if nativeRunning (which
             * the Java key wrappers check) isn't set yet */
            RockboxFramebuffer.nativeButtonHandler(KEYCODE_EXIT, true);
            RockboxFramebuffer.nativeButtonHandler(KEYCODE_EXIT, false);
            main.postDelayed(timeout, EXIT_TIMEOUT_MS);
        }
    };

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

    private static final Runnable drained = new Runnable() {
        public void run() { runPending(); }
    };

    private static void runPending()
    {
        main.removeCallbacks(requestExit);
        main.removeCallbacks(timeout);
        main.removeCallbacks(drained);
        if (pending != null && Y2CardMonitor.draining()) {
            main.postDelayed(drained, 50);
            return;
        }
        Runnable r = pending;
        pending = null;
        if (r != null)
            r.run();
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
