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

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Vibrator;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;
import java.util.HashSet;

/**
 * Innioasis Y2: carries out Y2Hold's decisions. Button events from every
 * path into Rockbox (RockboxFramebuffer.buttonHandler: the keys, and the
 * media button broadcasts that bring the wheel with the screen off) come
 * through key() and repeat(); this hands them to Rockbox, or not, buzzes,
 * and draws the countdown ring and the hold messages over the Rockbox
 * screen, in the style of the disk mode screen.
 */
public class Y2HoldOverlay extends View
{
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Y2Hold hold = new Y2Hold(new Glue());
    /* the overlay on screen now, if any; only touched on the main thread */
    private static Y2HoldOverlay current;
    /* what the overlay shows; only touched on the main thread */
    private static final int NONE = 0, RING = 1, MESSAGE = 2;
    private static int mode = NONE;
    private static boolean locking;
    private static long ringStart, messageUntil;
    private static String title, subtitle;
    /* the native result for the event key()/repeat() is handling */
    private static boolean result;

    private static final Runnable tick = new Runnable() {
        public void run() {
            synchronized (hold) {
                hold.tick(SystemClock.uptimeMillis());
            }
            schedule();
        }
    };

    private static final Runnable messageDone = new Runnable() {
        public void run() {
            if (mode == MESSAGE)
                show(NONE);
        }
    };

    /** RockboxFramebuffer.buttonHandler on the Y2. True when the event was
     * taken (passed to a Rockbox that wanted it, or held back). */
    static boolean key(int keycode, boolean down)
    {
        boolean r;
        synchronized (hold) {
            result = true;
            hold.key(keycode, down, SystemClock.uptimeMillis());
            r = result;
        }
        schedule();
        return r;
    }

    /** RockboxFramebuffer.buttonHandlerRepeat on the Y2. */
    static boolean repeat(int keycode)
    {
        synchronized (hold) {
            result = true;
            hold.repeat(keycode, SystemClock.uptimeMillis());
            return result;
        }
    }

    /** The content view for the Rockbox screen fb: fb with the overlay on
     * top, on the Y2; fb alone elsewhere. */
    static View wrap(Context c, View fb)
    {
        if (!RockboxFramebuffer.IS_Y2)
            return fb;
        FrameLayout box = new FrameLayout(c);
        box.addView(fb);
        box.addView(new Y2DatabaseOverlay(c));
        Y2HoldOverlay o = new Y2HoldOverlay(c);
        box.addView(o);
        current = o;
        o.refresh();
        return box;
    }

    /* the next ring or toggle moment, on the main thread */
    private static void schedule()
    {
        main.removeCallbacks(tick);
        long d;
        synchronized (hold) {
            d = hold.nextDeadline();
        }
        if (d >= 0)
            main.postAtTime(tick, d);
    }

    /* --- Y2Hold.Out: any thread, inside hold's lock --------------------- */

    private static final class Glue implements Y2Hold.Out
    {
        private final HashSet<Integer> hiddenKeys = new HashSet<Integer>();

        public void pass(int keycode, boolean down)
        {
            if (down && Y2DatabaseOverlay.showing() && Y2Hold.blockable(keycode)) {
                hiddenKeys.add(keycode);
                return;
            }
            if (hiddenKeys.remove(keycode) && !down)
                return;
            result = RockboxFramebuffer.nativeButtonHandler(keycode, down);
        }

        public void passRepeat(int keycode)
        {
            if (hiddenKeys.contains(keycode) ||
                    (Y2DatabaseOverlay.showing() && Y2Hold.blockable(keycode)))
                return;
            result = RockboxFramebuffer.nativeButtonHandlerRepeat(keycode);
        }

        public void back(boolean longPress)
        {
            if (Y2DatabaseOverlay.showing()) {
                if (!longPress) Y2CardMonitor.hideProgress();
                return;
            }
            RockboxFramebuffer.nativeBackPress(longPress);
        }

        public void ring(final boolean lock)
        {
            main.post(new Runnable() {
                public void run() {
                    locking = lock;
                    ringStart = SystemClock.uptimeMillis();
                    show(RING);
                }
            });
        }

        public void ringGone()
        {
            main.post(new Runnable() {
                public void run() {
                    if (mode == RING)
                        show(NONE);
                }
            });
        }

        public void toggled(final boolean on)
        {
            RockboxFramebuffer.nativeSetHold(on);
            main.post(new Runnable() {
                public void run() {
                    buzz();
                    message(on ? "HOLD ON" : "HOLD OFF", null);
                }
            });
        }

        public void blocked()
        {
            main.post(new Runnable() {
                public void run() {
                    message("HOLD ACTIVE", "Hold Back to turn off");
                }
            });
        }
    }

    /* --- drawing, on the main thread ------------------------------------- */

    private static void message(String t, String s)
    {
        title = t;
        subtitle = s;
        messageUntil = SystemClock.uptimeMillis() + Y2Hold.MESSAGE_MS;
        main.removeCallbacks(messageDone);
        main.postAtTime(messageDone, messageUntil);
        show(MESSAGE);
    }

    private static void show(int m)
    {
        mode = m;
        if (current != null)
            current.refresh();
    }

    private static void buzz()
    {
        Context c = current != null ? current.getContext() : RockboxService.getInstance();
        if (c == null)
            return;
        Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null)
            v.vibrate(60);
    }

    private final Paint dim = new Paint(), track = new Paint(), arc = new Paint(), text = new Paint();
    private final RectF oval = new RectF();

    private Y2HoldOverlay(Context c)
    {
        super(c);
        setFocusable(false);
        setClickable(false);
        dim.setColor(Color.argb(0xC0, 0, 0, 0));
        track.setColor(Color.DKGRAY);
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(10);
        track.setAntiAlias(true);
        arc.set(track);
        arc.setColor(Color.WHITE);
        text.setColor(Color.WHITE);
        text.setAntiAlias(true);
        text.setTextAlign(Paint.Align.CENTER);
    }

    private void refresh()
    {
        setVisibility(mode == NONE ? GONE : VISIBLE);
        invalidate();
    }

    private float sp(int v)
    {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                                         getResources().getDisplayMetrics());
    }

    private void line(Canvas c, String s, float y, int size, boolean bold)
    {
        text.setTextSize(sp(size));
        text.setTypeface(Typeface.create(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL));
        c.drawText(s, getWidth() / 2f, y, text);
    }

    @Override
    protected void onDraw(Canvas c)
    {
        if (mode == NONE)
            return;
        float w = getWidth(), h = getHeight(), cx = w / 2f;
        c.drawRect(0, 0, w, h, dim);
        if (mode == MESSAGE) {
            line(c, title, h / 2f - (subtitle != null ? sp(8) : -sp(10)), 30, true);
            if (subtitle != null)
                line(c, subtitle, h / 2f + sp(28), 20, false);
            return;
        }
        long span = Y2Hold.TOGGLE_MS - Y2Hold.RING_MS;
        long elapsed = Math.min(span, SystemClock.uptimeMillis() - ringStart);
        float r = 60, cy = h / 2f - 24;
        oval.set(cx - r, cy - r, cx + r, cy + r);
        c.drawOval(oval, track);
        c.drawArc(oval, -90, 360f * elapsed / span, false, arc);
        long left = (span - elapsed + 999) / 1000;
        line(c, Long.toString(Math.max(left, 1)), cy + sp(14), 40, true);
        line(c, locking ? "HOLD TO LOCK" : "HOLD TO UNLOCK", cy + r + sp(36), 22, true);
        postInvalidateOnAnimation();
    }
}
