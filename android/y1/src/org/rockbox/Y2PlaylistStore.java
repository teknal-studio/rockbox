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
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;

/**
 * Innioasis Y2: keeps the generated playlist tree in step with the card's
 * export.pdb, all or nothing.
 *
 * A stamp (the export's size and modified time, and GENERATOR_VERSION)
 * records the last sync attempt and how it went, so an unchanged export is
 * skipped, and one that failed isn't retried on every start. A sync writes
 * the new tree beside the live one (LIVE.new) and only then swaps it in;
 * on any failure the live tree stays as it was.
 *
 * Plain Java (no Android classes).
 */
final class Y2PlaylistStore
{
    /** Bump when the generated output changes, so every Y2 syncs again. */
    static final int GENERATOR_VERSION = 2;

    /** Why the last sync failed, for the log; null after a success. */
    static volatile String lastError;

    static String stampOf(File pdb)
    {
        return pdb.length() + ":" + pdb.lastModified() + ":" + GENERATOR_VERSION;
    }

    /** True unless stampFile records an attempt (ok or failed) on this very
     * export with this generator. */
    static boolean needsSync(File pdb, File stampFile)
    {
        String s = readLine(stampFile);
        String want = stampOf(pdb);
        return s == null || !(s.equals(want + " ok") || s.equals(want + " failed"));
    }

    /** Rebuild live from pdb, swap it in, and record the outcome in
     * stampFile. Returns true when the new tree is live. */
    static boolean sync(File pdb, File live, String cardRoot, boolean setTimes,
                        File stampFile, Y2PlaylistWriter.Progress progress)
    {
        File fresh = new File(live.getPath() + ".new");
        File old = new File(live.getPath() + ".old");
        String stamp = stampOf(pdb);
        try {
            /* leftovers of an interrupted run; a run stopped mid-swap
             * left the only tree in old: put it back first */
            if (!live.exists() && old.exists() && !old.renameTo(live))
                throw new IOException("can't restore " + old);
            delete(fresh);
            delete(old);
            Y2PlaylistWriter.write(Y2Pdb.open(pdb), fresh, cardRoot, setTimes, progress);
            if (live.exists() && !live.renameTo(old))
                throw new IOException("can't move " + live + " aside");
            if (!fresh.renameTo(live)) {
                old.renameTo(live);
                throw new IOException("can't move " + fresh + " into place");
            }
            delete(old);
            writeStamp(stampFile, stamp + " ok");
            lastError = null;
            return true;
        } catch (Exception e) {
            lastError = e.toString();
            delete(fresh);
            try {
                writeStamp(stampFile, stamp + " failed");
            } catch (IOException ignored) {
                /* nowhere to record it; the next start tries again */
            }
            return false;
        }
    }

    static void delete(File f)
    {
        File[] kids = f.listFiles();
        if (kids != null)
            for (File k : kids)
                delete(k);
        f.delete();
    }

    private static void writeStamp(File stampFile, String text) throws IOException
    {
        File tmp = new File(stampFile.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write((text + "\n").getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(stampFile)) {
            stampFile.delete();
            if (!tmp.renameTo(stampFile))
                throw new IOException("can't write " + stampFile);
        }
    }

    private static String readLine(File f)
    {
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                return r.readLine();
            } finally {
                r.close();
            }
        } catch (IOException e) {
            return null;
        }
    }

    /** java org.rockbox.Y2PlaylistStore PDB LIVE STAMP [--times]
     * [--fail-after N] [--check]: sync with card root /storage/sdcard1, or
     * with --check print "needed" or "current". --fail-after fails the
     * write after N playlists, for tests. Exit 1 when the sync failed. */
    public static void main(String[] args) throws Exception
    {
        File pdb = new File(args[0]), live = new File(args[1]), stamp = new File(args[2]);
        boolean times = false;
        int failAfter = -1;
        for (int i = 3; i < args.length; i++) {
            if ("--times".equals(args[i])) {
                times = true;
            } else if ("--fail-after".equals(args[i])) {
                failAfter = Integer.parseInt(args[++i]);
            } else if ("--check".equals(args[i])) {
                System.out.println(needsSync(pdb, stamp) ? "needed" : "current");
                return;
            }
        }
        final int limit = failAfter;
        final long start = System.currentTimeMillis();
        Y2PlaylistWriter.Progress p = new Y2PlaylistWriter.Progress() {
            public void playlistWritten(int done, int total) {
                if (limit >= 0 && done > limit)
                    throw new IllegalStateException("failure injected after " + limit);
            }
        };
        boolean ok = sync(pdb, live, "/storage/sdcard1", times, stamp, p);
        System.out.println((ok ? "synced" : "not synced (" + lastError + ")") + " in "
                           + (System.currentTimeMillis() - start) + " ms");
        System.exit(ok ? 0 : 1);
    }
}
