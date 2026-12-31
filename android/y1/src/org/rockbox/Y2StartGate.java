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

/**
 * Innioasis Y2: Rockbox's start and the handovers (Y2RockboxHandover: USB
 * disk mode, the playlist sync) decide under one lock.
 *
 * Before main(), RockboxService spends a while getting ready (unpacking
 * its files onto the storage). A handover that comes then must not share
 * the storage at once, with Rockbox about to start on it: it waits until
 * the start thread reaches claimStart(), which then cancels the start.
 * Afterwards the process is ended (processUsed), so Rockbox starts fresh.
 *
 * Plain Java (no Android classes).
 */
final class Y2StartGate
{
    static final Y2StartGate SHARED = new Y2StartGate();

    /** handOver(): go ahead now / once Rockbox has exited / once the start
     * thread is done getting ready (claimStart cancels the start). */
    static final int NOW = 0, AFTER_EXIT = 1, AFTER_PREPARATION = 2;

    private boolean preparing, running, started, handingOver, cancelled;

    /** The start thread begins getting ready. */
    synchronized void prepare() { preparing = true; }

    /** The start thread, right before main(): true to start Rockbox,
     * false when a handover came meanwhile (it runs now instead). */
    synchronized boolean claimStart()
    {
        preparing = false;
        if (handingOver) {
            cancelled = true;
            return false;
        }
        running = started = true;
        return true;
    }

    /** main() returned. */
    synchronized void exited() { running = false; }

    /** A handover begins: when its work may run. */
    synchronized int handOver()
    {
        if (running) {
            handingOver = true;
            return AFTER_EXIT;
        }
        if (preparing) {
            handingOver = true;
            return AFTER_PREPARATION;
        }
        return NOW;
    }

    /** Rockbox stepped aside, or didn't start, for a handover: whoever
     * asked ends the process. */
    synchronized boolean handingOver() { return handingOver; }

    /** Rockbox started, or its start was used up, in this process: only a
     * new process starts it again. */
    synchronized boolean occupied() { return preparing || started || cancelled; }

    synchronized boolean processUsed() { return started || cancelled; }

    /** java org.rockbox.Y2StartGate STEP...: prepare, claim, exited,
     * handover, handing, used; prints each result. For tests. */
    public static void main(String[] args)
    {
        Y2StartGate g = new Y2StartGate();
        String[] names = { "now", "after-exit", "after-prep" };
        for (String a : args) {
            if ("prepare".equals(a))
                g.prepare();
            else if ("claim".equals(a))
                System.out.println(g.claimStart());
            else if ("exited".equals(a))
                g.exited();
            else if ("handover".equals(a))
                System.out.println(names[g.handOver()]);
            else if ("handing".equals(a))
                System.out.println(g.handingOver());
            else if ("used".equals(a))
                System.out.println(g.processUsed());
            else
                throw new IllegalArgumentException(a);
        }
    }
}
