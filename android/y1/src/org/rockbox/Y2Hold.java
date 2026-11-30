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

import java.util.HashSet;
import java.util.Set;

/**
 * Innioasis Y2: a software hold switch, like the old iPods' one.
 *
 * Holding Back for TOGGLE_MS turns hold on, and the same hold turns it off;
 * from RING_MS a countdown ring shows, and letting go while it shows
 * cancels. While hold is on, the click wheel buttons (blockable) reach
 * Rockbox no more and only bring up a message. The volume keys and the
 * keys Java itself sends (Stop) always pass.
 *
 * Back never reaches Rockbox as it happens: a whole press is handed over on
 * release, short or long (LONG_PRESS_MS, button.c's first repeat), so a
 * hold that becomes the ring never also opens a menu.
 *
 * This class only decides; Out acts (Y2HoldOverlay). Plain Java (no
 * Android classes). Calls may come from several threads.
 */
final class Y2Hold
{
    static final long LONG_PRESS_MS = 300;
    static final long RING_MS = 1000;
    static final long TOGGLE_MS = 4000;
    static final long MESSAGE_MS = 1500;

    static final int BACK = 4; /* KeyEvent.KEYCODE_BACK */

    interface Out
    {
        /** Hand the event to Rockbox as it is. */
        void pass(int keycode, boolean down);
        void passRepeat(int keycode);
        /** A whole Back press, on release. */
        void back(boolean longPress);
        /** The countdown ring appears; it fills over TOGGLE_MS - RING_MS. */
        void ring(boolean locking);
        void ringGone();
        void toggled(boolean on);
        /** Show the hold message, or keep it up. */
        void blocked();
    }

    private final Out out;
    private boolean on = false;
    private long backDownAt = -1;
    private boolean ringShown, toggledThisPress;
    private final Set<Integer> passedDown = new HashSet<Integer>();

    Y2Hold(Out out) { this.out = out; }

    /** Centre, Play/Pause, the wheel (Play and Pause), Next, Previous, Back. */
    static boolean blockable(int keycode)
    {
        switch (keycode) {
            case 66:  /* ENTER, Centre */
            case 85:  /* MEDIA_PLAY_PAUSE */
            case 126: /* MEDIA_PLAY, wheel back */
            case 127: /* MEDIA_PAUSE, wheel forward */
            case 87:  /* MEDIA_NEXT */
            case 88:  /* MEDIA_PREVIOUS */
            case BACK:
                return true;
            default:
                return false;
        }
    }

    synchronized boolean on() { return on; }

    synchronized void key(int keycode, boolean down, long nowMs)
    {
        if (keycode == BACK) {
            back(down, nowMs);
            return;
        }
        if (down) {
            if (on && blockable(keycode)) {
                passedDown.remove(keycode);
                out.blocked();
                return;
            }
            passedDown.add(keycode);
            out.pass(keycode, true);
        } else if (!blockable(keycode) || passedDown.remove(keycode)) {
            out.pass(keycode, false);
        }
    }

    synchronized void repeat(int keycode, long nowMs)
    {
        if (keycode == BACK)
            return; /* the press is timed from its down */
        if (on && blockable(keycode) && !passedDown.contains(keycode))
            out.blocked();
        else
            out.passRepeat(keycode);
    }

    synchronized void tick(long nowMs)
    {
        if (backDownAt < 0 || toggledThisPress)
            return;
        long held = nowMs - backDownAt;
        if (!ringShown && held >= RING_MS) {
            ringShown = true;
            out.ring(!on);
        }
        if (held >= TOGGLE_MS) {
            toggledThisPress = true;
            on = !on;
            out.toggled(on);
            out.ringGone();
            ringShown = false;
        }
    }

    synchronized long nextDeadline()
    {
        if (backDownAt < 0 || toggledThisPress)
            return -1;
        return backDownAt + (ringShown ? TOGGLE_MS : RING_MS);
    }

    private void back(boolean down, long nowMs)
    {
        if (down) {
            if (backDownAt >= 0)
                return; /* already down */
            backDownAt = nowMs;
            ringShown = toggledThisPress = false;
            return;
        }
        if (backDownAt < 0)
            return; /* a release without its press */
        tick(nowMs);
        long held = nowMs - backDownAt;
        boolean wasRing = ringShown, wasToggle = toggledThisPress;
        backDownAt = -1;
        ringShown = toggledThisPress = false;
        if (wasToggle)
            return;
        if (wasRing)
            out.ringGone();
        else if (on)
            out.blocked();
        else
            out.back(held >= LONG_PRESS_MS);
    }

    /** java org.rockbox.Y2Hold EVENT...: replay down:K:T, up:K:T and
     * rep:K:T (keycode K at T ms), ticking at every deadline on the way,
     * and print one line per Out call. For tests. */
    public static void main(String[] args)
    {
        final Y2Hold h = new Y2Hold(new Out() {
            public void pass(int k, boolean d) { System.out.println("pass " + k + (d ? " down" : " up")); }
            public void passRepeat(int k) { System.out.println("repeat " + k); }
            public void back(boolean l) { System.out.println(l ? "back long" : "back short"); }
            public void ring(boolean l) { System.out.println(l ? "ring lock" : "ring unlock"); }
            public void ringGone() { System.out.println("ring gone"); }
            public void toggled(boolean o) { System.out.println(o ? "hold on" : "hold off"); }
            public void blocked() { System.out.println("blocked"); }
        });
        long last = 0;
        for (String a : args) {
            String[] p = a.split(":");
            int k = Integer.parseInt(p[1]);
            long t = Long.parseLong(p[2]);
            h.runUntil(t);
            if ("down".equals(p[0]))
                h.key(k, true, t);
            else if ("up".equals(p[0]))
                h.key(k, false, t);
            else
                h.repeat(k, t);
            last = t;
        }
        h.runUntil(last + 10000);
    }

    private void runUntil(long t)
    {
        for (long d = nextDeadline(); d >= 0 && d <= t; d = nextDeadline())
            tick(d);
    }
}
