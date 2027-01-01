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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileOutputStream;
import java.io.IOException;

/** One native session per mount. Only the short generation checks share
 * a monitor with the receiver. All filesystem work runs off the looper. */
final class Y2CardState {
    static final String CARD = "/storage/sdcard1";
    private final File owner, loss;
    private long generation, prepared;
    // This lock is only for private file operations, never the receiver.
    private final Object files = new Object();
    // PENDING is the unmounted sample before Android starts checking the card.
    enum Mount { UNKNOWN, SHARED, PENDING, CHECKING, MOUNTED, ABSENT }
    private Mount mount = Mount.UNKNOWN;
    private String id;
    boolean reset, returnToRoot, catalog;

    Y2CardState(File dir) {
        owner = new File(dir, "database.owner");
        loss = new File(dir, "card.removed");
    }

    synchronized boolean observe(Mount next) {
        if (mount == next) return false;
        // The same unavailable session can stay open throughout startup.
        boolean stillWaiting = mount == Mount.PENDING && next == Mount.CHECKING;
        mount = next;
        if (stillWaiting) return false;
        ++generation;
        return true;
    }

    synchronized boolean beforeMountCheck() {
        return mount == Mount.UNKNOWN || mount == Mount.SHARED || mount == Mount.PENDING;
    }

    synchronized boolean lose(String path, boolean sharing) {
        // The receiver filters pre-check unmounts. Confirmed absence on
        // return from USB must still invalidate the previous owner.
        return CARD.equals(path) && !sharing && mount != Mount.UNKNOWN && observe(Mount.ABSENT);
    }

    synchronized long generation() { return generation; }
    boolean sessionOnly() { return id == null; }
    synchronized boolean mounted() { return mount == Mount.MOUNTED; }
    synchronized boolean isCurrent(long token) {
        return mounted() && generation == token;
    }

    // A new mount can race claimStart(). Only a freshly prepared session
    // may expose that mount to native code while the old process retires.
    synchronized boolean preparedMount() { return isCurrent(prepared); }

    void recordLoss() throws IOException {
        synchronized (files) {
            try { loss.createNewFile(); }
            finally { owner.delete(); }
        }
    }

    void prepare(String cardId) {
        boolean defer;
        synchronized (this) {
            prepared = generation;
            defer = mount != Mount.MOUNTED && mount != Mount.ABSENT;
        }
        id = cardId;
        String previous = defer ? null : line(owner);
        returnToRoot = loss.exists() || (!defer && previous != null && !previous.equals(id));
        reset = returnToRoot || (!defer && (id == null || !id.equals(previous)));
    }

    // Called by the boot thread only after native cleanup, before any scan.
    void databaseClean() throws IOException {
        synchronized (files) {
            if (prepared != generation()) throw new IOException("card changed");
            if (owner.exists() && !owner.delete()) throw new IOException("old database owner");
            if (id != null && mounted()) {
                File tmp = new File(owner.getPath() + ".tmp");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    out.write(id.getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                if (!isCurrent(prepared) || !tmp.renameTo(owner))
                    throw new IOException("database owner");
            }
        }
    }

    void rootReached() {
        synchronized (files) {
            if (prepared == generation()) loss.delete();
        }
    }

    private static String line(File file) {
        try {
            BufferedReader in = new BufferedReader(new FileReader(file));
            try { return in.readLine(); }
            finally { in.close(); }
        } catch (IOException e) {
            return null;
        }
    }

    // Exclude the internal eMMC. An unreadable or ambiguous SD identity
    // authorizes only fresh work in this process, never a cache hit.
    static String cardId(File hosts) {
        String found = null;
        File[] controllers = hosts.listFiles();
        if (controllers == null) return null;
        for (File controller : controllers) {
            File[] cards = controller.listFiles();
            if (cards == null) continue;
            for (File card : cards) {
                if (!card.getName().startsWith(controller.getName() + ":")
                        || !"SD".equals(line(new File(card, "type")))) continue;
                String cid = line(new File(card, "cid"));
                if (found != null || cid == null || !cid.matches("[0-9a-fA-F]{32}")
                        || cid.matches("0+")) return null;
                found = cid;
            }
        }
        return found;
    }
}
