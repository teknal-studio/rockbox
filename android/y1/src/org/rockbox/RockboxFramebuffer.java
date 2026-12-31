/***************************************************************************
 *             __________               __   ___.
 *   Open      \______   \ ____   ____ |  | _\_ |__   _______  ___
 *   Source     |       _//  _ \_/ ___\|  |/ /| __ \ /  _ \  \/  /
 *   Jukebox    |    |   (  <_> )  \___|    < | \_\ (  <_> > <  <
 *   Firmware   |____|_  /\____/ \___  >__|_ \|___  /\____/__/\_ \
 *                     \/            \/     \/    \/            \/
 * $Id$
 *
 * Copyright (C) 2010 Thomas Martitz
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

package org.rockbox;

import java.nio.ByteBuffer;

import org.rockbox.RockboxService;
import org.rockbox.Helper.Connectivity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;
import android.os.Vibrator;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.graphics.Paint;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public class RockboxFramebuffer extends SurfaceView 
                                 implements SurfaceHolder.Callback
{
    private final DisplayMetrics metrics;
    private final ViewConfiguration view_config;
    private Bitmap btm;
    private final Paint sharpPaint = new Paint();

    /* surface lifecycle states/objects */
    private final Object surfaceLock = new Object();
    private long surfaceGeneration;
    private boolean surfaceReady = false;
    private boolean surfaceEnabled = false;

    /* watchdog for detecting freezes */
    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private volatile long lastUpdateTime = 0;
    private static final long WATCHDOG_TIMEOUT_MS = 5000;

    private static final int[] duration_mapping = {
        0, 1, 2, 3, 4, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50
    };

    private static final int CENTER_KEYCODE = KeyEvent.KEYCODE_ENTER;
    private static final int PLAY_KEYCODE = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    private static final int SCROLL_BACK_KEYCODE = KeyEvent.KEYCODE_MEDIA_PLAY;
    private static final int SCROLL_FWD_KEYCODE = KeyEvent.KEYCODE_MEDIA_PAUSE;
    private static final int SKIP_NEXT_KEYCODE = KeyEvent.KEYCODE_MEDIA_NEXT;
    private static final int SKIP_PREV_KEYCODE = KeyEvent.KEYCODE_MEDIA_PREVIOUS;

    private static final int BACK_KEYCODE = 4;

    /* Innioasis Y2: its wheel and Previous/Next reach Android as DPAD keys
     * (scancodes 103/108 and 105/106 through Generic.kl), where the Y1 sends
     * the media keys above. A Y2 ROM can map them in its key layout, which
     * also lets them reach the media button receiver with the screen off.
     * This translation covers a ROM that doesn't. */
    public static final boolean IS_Y2 = "Y2".equals(android.os.Build.DEVICE);

    static int translateKey(int keyCode) {
        if (!IS_Y2)
            return keyCode;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:    return SCROLL_BACK_KEYCODE; /* wheel anticlockwise */
            case KeyEvent.KEYCODE_DPAD_DOWN:  return SCROLL_FWD_KEYCODE;  /* wheel clockwise */
            case KeyEvent.KEYCODE_DPAD_LEFT:  return SKIP_PREV_KEYCODE;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return SKIP_NEXT_KEYCODE;
            default:                          return keyCode;
        }
    }
    private Handler longPressHandler = new Handler(Looper.getMainLooper());
    private PowerManager powerManager;
    private long centerPressStartTime = 0;
    private boolean centerIsHeld = false;
    private boolean centerSleepTriggered = false;
    private static final long REPEAT_THRESHOLD_MS = 250;
    private static final long SLEEP_THRESHOLD_MS = 1000;
    private static final long SHUTDOWN_THRESHOLD_MS = 5000;

    private static long lastScrollPressTime = 0;
    private static final long SCROLL_REPEAT_THRESHOLD_MS = 100;

    private boolean centerRepeat = false;
    private Runnable centerShutdownRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                RockboxService s = RockboxService.getInstance();
                s.shutdownDevice(0);
                Log.d("RockboxButton", "Shutdown device...");
            } catch (Exception e) {
                Log.e("RockboxButton", "Shutdown failed: " + e.getMessage());
            }
        }
    };

    /* first stage init; needs to run from a thread that has a Looper 
     * setup stuff that needs a Context */
    public RockboxFramebuffer(Context c)
    {
        super(c);
        if (IS_Y2) RockboxPCM.refreshVolume();
        metrics = c.getResources().getDisplayMetrics();
        view_config = ViewConfiguration.get(c);
        getHolder().addCallback(this);
        /* Needed so we can catch KeyEvents */
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        /* don't draw until native is ready (2nd stage) */
        setEnabled(false);
        sharpPaint.setFilterBitmap(false);
        powerManager = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
    }

    private void update(ByteBuffer framebuffer)
    {
        final long token;
        /* check if surface ready before drawing */
        synchronized (surfaceLock) {
            if (!surfaceReady) {
                return;
            }
            token = IS_Y2 ? Y2BootProgress.SHARED.frameToken(surfaceGeneration) : 0;
        }

        SurfaceHolder holder = getHolder();                            
        Canvas c = holder.lockCanvas();
        if (c == null) {
            Log.w("RockboxFramebuffer", "update: lockCanvas returned null");
            return;
        }

        btm.copyPixelsFromBuffer(framebuffer);
        synchronized (holder)
        { /* draw */
            c.drawBitmap(btm, 0.0f, 0.0f, null);
        }
        holder.unlockCanvasAndPost(c);
        if (token != 0) Y2BootProgress.SHARED.framePosted(token);

        /* last drawing (used by watchdog) */
        lastUpdateTime = System.currentTimeMillis();
    }
    
    private void update(ByteBuffer framebuffer, Rect dirty)
    {
        final long token;
        /* Check if surface is ready before attempting to draw */
        synchronized (surfaceLock) {
            if (!surfaceReady) {
                return;
            }
            token = IS_Y2 ? Y2BootProgress.SHARED.frameToken(surfaceGeneration) : 0;
        }

        SurfaceHolder holder = getHolder();                            
        Canvas c = holder.lockCanvas(dirty);

        if (c == null) {
            Log.w("RockboxFramebuffer", "update(dirty): lockCanvas returned null");
            return;
        }

        /* can't copy a partial buffer, but it doesn't make a noticeable difference anyway */
        btm.copyPixelsFromBuffer(framebuffer);
        synchronized (holder)
        {   /* draw */
            c.drawBitmap(btm, dirty, dirty, null);
        }
        holder.unlockCanvasAndPost(c);
        if (token != 0) Y2BootProgress.SHARED.framePosted(token);

        /* last drawing (used by watchdog) */
        lastUpdateTime = System.currentTimeMillis();
    }

    public boolean onTouchEvent(MotionEvent me)
    {        
        int x = (int) me.getX();
        int y = (int) me.getY();

        switch (me.getAction())
        {
        case MotionEvent.ACTION_CANCEL:
        case MotionEvent.ACTION_UP:
            touchHandler(false, x, y);
            return true;
        case MotionEvent.ACTION_MOVE:
        case MotionEvent.ACTION_DOWN:
            touchHandler(true, x, y);
            return true;
        }

        return false;
    }

    public boolean onKeyDown(int rawKeyCode, KeyEvent event) {
        final int keyCode = translateKey(rawKeyCode);
        long currentTime = System.currentTimeMillis();

        /* Each delivered down, including repeats, precedes wheel filtering. */
        if (IS_Y2 && (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                      || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN))
            return RockboxPCM.volumeKey(keyCode == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);

        /* Y2: Back goes to the hold switch, which hands Rockbox each
         * whole press on release (Y2Hold); Android's repeats add nothing */
        if (IS_Y2 && keyCode == BACK_KEYCODE) {
            if (event.getRepeatCount() == 0)
                buttonHandler(keyCode, true);
            return true;
        }

        if (keyCode == CENTER_KEYCODE) {
            if (event.getRepeatCount() == 0) {
                centerPressStartTime = event.getEventTime();
                centerIsHeld = false;
                centerSleepTriggered = false;
                /* Y2: Centre never shuts down; the Power button does */
                if (!IS_Y2)
                    longPressHandler.postDelayed(centerShutdownRunnable, SHUTDOWN_THRESHOLD_MS);
                return buttonHandler(keyCode, true);  
            } else {
                centerIsHeld = true;
                /* Y2: holding Centre is only the context menu, which the
                 * core opens itself from the held button. It has a Power
                 * button for sleep, so Centre doesn't sleep on release. */
                if (IS_Y2)
                    return true;
                long elapsed = event.getEventTime() - centerPressStartTime;
                if (elapsed >= SLEEP_THRESHOLD_MS && !centerSleepTriggered) {
                    centerSleepTriggered = true;
                    Log.d("RockboxButton", "trigger sleep on release");
                }
                return true;
            }
        }
        
        /* Other keys as before */
        if (event.getRepeatCount() > 0) {
            return buttonHandlerRepeat(keyCode);
        } else {
            if ((keyCode == SCROLL_BACK_KEYCODE || keyCode == SCROLL_FWD_KEYCODE) && 
                (currentTime - lastScrollPressTime <= SCROLL_REPEAT_THRESHOLD_MS)){
                lastScrollPressTime = currentTime;

                return buttonHandlerRepeat(keyCode);
            } else {
                if (keyCode == SCROLL_BACK_KEYCODE || keyCode == SCROLL_FWD_KEYCODE){
                    buttonHandler(keyCode, true);
                    new Thread(new Runnable() {
                        public void run() {
                            try {
                                Thread.sleep(50);
                                buttonHandler(keyCode, false);
                            } catch (Exception e) {
                                Log.e("RockboxButton", "Failed to send buttonHandler(keyCode, false): " + e.getMessage());
                                e.printStackTrace();
                            }
                        }
                    }).start();
                    return true;
                }
                return buttonHandler(keyCode, true);
            }
        }
    }

    public boolean onKeyUp(int rawKeyCode, KeyEvent event) {
        final int keyCode = translateKey(rawKeyCode);
        if (IS_Y2 && (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                      || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN))
            return true; /* handled on key down */
        if (IS_Y2 && keyCode == BACK_KEYCODE)
            return buttonHandler(keyCode, false);
        long currentTime = System.currentTimeMillis();
        if (keyCode == CENTER_KEYCODE) {

            longPressHandler.removeCallbacks(centerShutdownRunnable);
            
            long holdDuration = event.getEventTime() - centerPressStartTime;

            if (IS_Y2) {
                /* the core already saw the hold as repeats; just release */
                buttonHandler(keyCode, false);
            } else if (centerSleepTriggered) {
                try {
                    powerManager.goToSleep(SystemClock.uptimeMillis());
                    /* goToSleep only requests sleep, this takes some time
                        So we make sure */
                    Thread.sleep(1000);
                    buttonHandler(keyCode, false);
                    Log.d("RockboxButton", "Device put to sleep");
                } catch (Exception e) {
                    Log.e("RockboxButton", "Failed to put device to sleep: " + e.getMessage());
                }
            } else if (holdDuration >= REPEAT_THRESHOLD_MS && centerIsHeld) {
                try {
                    buttonHandlerRepeat(keyCode);
                    Thread.sleep(10);
                    buttonHandler(keyCode, false);
                } catch (Exception e) {
                    Log.e("RockboxButton", "Failed to send center repeat + key up: " + e.getMessage());
                }
            } else {
                buttonHandler(keyCode, false);
            }
            
            centerPressStartTime = 0;
            centerIsHeld = false;
            centerSleepTriggered = false;
            return true;
        }
        
        /* Other keys */

        if ((keyCode == SCROLL_BACK_KEYCODE || keyCode == SCROLL_FWD_KEYCODE) && 
            (currentTime - lastScrollPressTime <= SCROLL_REPEAT_THRESHOLD_MS)){
            lastScrollPressTime = currentTime;
            return true;
        } else {
            if (keyCode == SCROLL_BACK_KEYCODE || keyCode == SCROLL_FWD_KEYCODE) {
                lastScrollPressTime = currentTime;
                return true;
            }
            return buttonHandler(keyCode, false);
        }
    } 

    private int getDpi()
    {
        return metrics.densityDpi;
    }

    private int getScrollThreshold()
    {
        return view_config.getScaledTouchSlop();
    }

    private native void touchHandler(boolean down, int x, int y);
    /* Every button event for Rockbox comes through these two: the keys
     * here, and the media button broadcasts (MediaButtonReceiver,
     * RockboxService) that bring the wheel with the screen off. On the Y2
     * the hold switch decides first (Y2HoldOverlay). */
    /* The native handlers wait, on the calling (main) thread, until
     * Rockbox's core runs. While its start is postponed (disk mode, a
     * playlist sync) or after it exited for one, that never happens, and
     * the broadcasts that would start it queue behind the wait: drop the
     * key (taken, so Android doesn't act on it either). */
    public static boolean buttonHandler(int keycode, boolean state)
    {
        if (!RockboxService.nativeRunning || (IS_Y2 && !Y2BootProgress.SHARED.inputReady()))
            return true;
        return IS_Y2 ? Y2HoldOverlay.key(keycode, state)
                     : nativeButtonHandler(keycode, state);
    }

    public static boolean buttonHandlerRepeat(int keycode)
    {
        if (!RockboxService.nativeRunning || (IS_Y2 && !Y2BootProgress.SHARED.inputReady()))
            return true;
        return IS_Y2 ? Y2HoldOverlay.repeat(keycode)
                     : nativeButtonHandlerRepeat(keycode);
    }

    native static boolean nativeButtonHandler(int keycode, boolean state);
    native static boolean nativeButtonHandlerRepeat(int keycode);
    /* Y2: a whole Back press, on release; the hold flag for the theme */
    native static void nativeBackPress(boolean longPress);
    native static void nativeSetHold(boolean on);
    public native static void triggerVibrationNative(int baseDuration, int boostDuration);

    private native void nativeSurfaceCreated(SurfaceHolder holder);

    /* The native side waits, on this main thread, until Rockbox's core is
     * running. Rockbox's start can be postponed until its storage is
     * mounted, which a broadcast on this same thread reports (the Y2's USB
     * disk mode, RockboxService.startService), so blocking here would
     * deadlock. Until the core runs, try again shortly instead. */
    public void surfaceCreated(final SurfaceHolder holder)
    {
        if (RockboxService.nativeRunning) {
            nativeSurfaceCreated(holder);
            return;
        }
        postDelayed(new Runnable() {
            public void run() {
                if (holder.getSurface() != null && holder.getSurface().isValid())
                    surfaceCreated(holder);
            }
        }, 200);
    }
    
    /* Add native method to force a full redraw from native code */
    public native void forceFullRedraw();
      
    /* Add native method to get virtual framebuffer dimensions */
    public native void getVirtualFramebufferDimensions(int[] dimensions);

    /* Trigger vibration for button feedback */
    public static void triggerVibration(Context context, int baseDuration, int boostDuration, boolean hapticImmediate) {
        try {
            Vibrator vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator != null) {
                int base_ms = duration_mapping[baseDuration];
                int boost_ms = boostDuration;
                int total_ms;
                if (hapticImmediate){
                    total_ms = base_ms;
                } else {
                    total_ms = base_ms + boost_ms;
                }
                vibrator.vibrate(total_ms);
            } else {
                android.util.Log.e("RockboxFramebuffer", "Vibrator is null");
            }
        } catch (Exception e) {
            android.util.Log.e("RockboxFramebuffer", "Vibration error: " + e.getMessage());
        }
        
    }
    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            long timeSinceLastUpdate = now - lastUpdateTime;

            if (timeSinceLastUpdate > WATCHDOG_TIMEOUT_MS) {
                Log.e("RockboxFramebuffer", "WATCHDOG: No framebuffer update for " +
                      (timeSinceLastUpdate / 1000) + "s, forcing redraw");
                forceFullRedraw();
            }

            /* Schedule next check */
            watchdogHandler.postDelayed(this, WATCHDOG_TIMEOUT_MS);
        }
    };

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        /* Create bitmap with the appropriate dimensions */
        Log.d("RockboxFramebuffer", "surfaceChanged: w=" + width + " h=" + height);

        /* recycle old btm before creating new one to prevent mem leaks */
        if (btm != null && !btm.isRecycled()) {
            btm.recycle();
        }
        btm = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
        
        /* mark surface as ready for drawing */
        synchronized (surfaceLock) {
            if (IS_Y2) surfaceGeneration = Y2BootProgress.SHARED.attachSurface();
            surfaceReady = true;
            surfaceEnabled = true;
        }

        /* start watchdog */
        lastUpdateTime = System.currentTimeMillis();
        watchdogHandler.postDelayed(watchdogRunnable, WATCHDOG_TIMEOUT_MS);

        setEnabled(true);
        /* Trigger a full framebuffer redraw from native code */
        forceFullRedraw();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.d("RockboxFramebuffer", "surfaceDestroyed");

        /* stop watchdog */
        watchdogHandler.removeCallbacks(watchdogRunnable);

        /* mark surface as not ready (prevent drawing while surface is being destroyed) */
        synchronized (surfaceLock) {
            if (IS_Y2) Y2BootProgress.SHARED.detachSurface(surfaceGeneration);
            surfaceReady = false;
            surfaceEnabled = false;
        }

        setEnabled(false);
        if (btm != null) {
            btm.recycle();
            btm = null;
        }
    }

}
