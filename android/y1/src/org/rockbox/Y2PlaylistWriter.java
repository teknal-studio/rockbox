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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Innioasis Y2: writes a rekordbox export's playlist tree as folders of
 * .m3u8 files for Rockbox's playlist catalog. A port of write_playlists in
 * tools/pdb_playlists.py, whose output it matches byte for byte
 * (tests/test_y2_playlist_sync.py): same cleaned names, same " (2)" for
 * names that clash, same lines, and, with setTimes, the same modified times,
 * which carry the rekordbox order for "sort playlists: oldest".
 *
 * The Y2's internal storage doesn't keep those times, so each folder also
 * gets ORDER_FILE: its entries' names in rekordbox order, one per line,
 * which the fork's playlist catalog reads (apps/filetree.c).
 *
 * Plain Java (no Android classes).
 */
final class Y2PlaylistWriter
{
    /* tools/pdb_playlists.py: ORDER_EPOCH (2020-01-01) and ORDER_STEP, wider
     * than FAT's 2 second time resolution */
    static final long ORDER_EPOCH = 1577836800L;
    static final long ORDER_STEP = 10L;
    static final String ORDER_FILE = ".order";

    interface Progress
    {
        void playlistWritten(int done, int total);
    }

    private final Y2Pdb db;
    private final String cardRoot;
    private final boolean setTimes;
    private final Progress progress;
    private final int total;
    private int folders, playlists;

    private Y2PlaylistWriter(Y2Pdb db, String cardRoot, boolean setTimes, Progress p)
    {
        this.db = db;
        this.cardRoot = stripRight(cardRoot, "/");
        this.setTimes = setTimes;
        this.progress = p;
        int n = 0;
        for (Y2Pdb.Node node : db.nodes().values())
            if (!node.folder)
                n++;
        total = n;
    }

    /** Mirror db's playlist tree into outDir, which must not exist yet.
     * Returns {folders, playlists}. */
    static int[] write(Y2Pdb db, File outDir, String cardRoot, boolean setTimes,
                       Progress progress) throws IOException
    {
        if (outDir.exists())
            throw new IOException(outDir + " already exists");
        if (!outDir.mkdirs())
            throw new IOException("can't create " + outDir);
        Y2PlaylistWriter w = new Y2PlaylistWriter(db, cardRoot, setTimes, progress);
        w.visit(0, outDir);
        return new int[] { w.folders, w.playlists };
    }

    private void visit(int parent, File dir) throws IOException
    {
        Set<String> used = new HashSet<String>();
        StringBuilder order = new StringBuilder();
        List<Y2Pdb.Node> kids = db.children(parent);
        int pos = 0;
        for (Y2Pdb.Node n : kids) {
            pos++;
            String name = fsName(n.name), base = name;
            for (int i = 2; used.contains(casefold(name)); i++)
                name = base + " (" + i + ")";
            used.add(casefold(name));
            order.append(n.folder ? name : name + ".m3u8").append('\n');
            long stamp = (ORDER_EPOCH + pos * ORDER_STEP) * 1000L;
            if (n.folder) {
                folders++;
                File sub = new File(dir, name);
                if (!sub.isDirectory() && !sub.mkdirs())
                    throw new IOException("can't create " + sub);
                visit(n.id, sub);
                time(sub, stamp);
                continue;
            }
            playlists++;
            StringBuilder sb = new StringBuilder("#EXTM3U\n");
            for (int tid : db.entries(n.id)) {
                Y2Pdb.Track t = db.track(tid);
                if (t == null) /* an entry for a track the export doesn't have */
                    continue;
                sb.append("#EXTINF:").append(t.duration).append(',')
                  .append(t.artist).append(" - ").append(t.title).append('\n')
                  .append(cardRoot).append(t.path).append('\n');
            }
            File f = new File(dir, name + ".m3u8");
            writeFile(f, sb.toString());
            time(f, stamp);
            if (progress != null)
                progress.playlistWritten(playlists, total);
        }
        if (!kids.isEmpty())
            writeFile(new File(dir, ORDER_FILE), order.toString());
    }

    private static void writeFile(File f, String text) throws IOException
    {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }

    private void time(File f, long ms) throws IOException
    {
        if (setTimes && !f.setLastModified(ms))
            throw new IOException("can't set the time of " + f);
    }

    /* --- tools/pdb_playlists.py's name rules ------------------------------ */

    /** fs_name: a FAT/exFAT-legal name that still reads like the rekordbox one. */
    static String fsName(String name)
    {
        String s = name.replaceAll("[\\\\/]", "-").replaceAll("[:*?\"<>|]", "_");
        s = stripRight(pyStrip(s), ". ");
        return s.length() == 0 ? "_" : s;
    }

    /** Python's str.casefold(), as far as names here need: maps "\u00df" to "ss". */
    static String casefold(String s)
    {
        return s.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    /** Python's str.strip(): every character str.isspace() accepts. */
    static String pyStrip(String s)
    {
        int a = 0, b = s.length();
        while (a < b && pySpace(s.charAt(a)))
            a++;
        while (b > a && pySpace(s.charAt(b - 1)))
            b--;
        return s.substring(a, b);
    }

    private static boolean pySpace(char c)
    {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
    }

    private static String stripRight(String s, String chars)
    {
        int b = s.length();
        while (b > 0 && chars.indexOf(s.charAt(b - 1)) >= 0)
            b--;
        return s.substring(0, b);
    }

    /** java org.rockbox.Y2PlaylistWriter export.pdb OUTDIR [--times]: write
     * the tree for the card root /storage/sdcard1. Exit 2 on a bad database
     * or an existing OUTDIR. */
    public static void main(String[] args) throws Exception
    {
        boolean times = args.length > 2 && "--times".equals(args[2]);
        long start = System.currentTimeMillis();
        int[] r;
        try {
            r = write(Y2Pdb.open(new File(args[0])), new File(args[1]),
                      "/storage/sdcard1", times, null);
        } catch (IOException e) {
            System.err.println("not written: " + e.getMessage());
            System.exit(2);
            return;
        }
        System.out.println("wrote " + r[0] + " folders and " + r[1] + " playlists in "
                           + (System.currentTimeMillis() - start) + " ms");
    }
}
