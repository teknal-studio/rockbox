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
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Innioasis Y2: the playlists in a rekordbox USB export
 * (PIONEER/rekordbox/export.pdb), read for the Y2's own playlist sync.
 *
 * A port of tools/pdb_playlists.py (Deep Symmetry's crate-digger analysis of
 * the DeviceSQL format), reading only the tables playlists need: tracks (0),
 * artists (2), playlist tree (7) and playlist entries (8). Built for big
 * libraries: the file is mapped, not loaded onto the Java heap, and track
 * rows are indexed by ID and decoded only when asked for.
 *
 * Plain Java (no Android classes), so tests run it on a desktop JDK
 * (tests/test_y2_playlist_sync.py).
 */
final class Y2Pdb
{
    static final int T_TRACKS = 0, T_ARTISTS = 2, T_TREE = 7, T_ENTRIES = 8;

    static final class Node
    {
        int id, parent, sort;
        boolean folder;
        String name;
    }

    static final class Track
    {
        String artist, title, path;
        int duration;
    }

    private final ByteBuffer d;
    private final int pageLen;
    private final Map<Integer, int[]> tables = new HashMap<Integer, int[]>();
    private final Map<Integer, String> artists = new HashMap<Integer, String>();
    private final Map<Integer, Integer> trackRows = new HashMap<Integer, Integer>();
    private final Map<Integer, Node> tree = new LinkedHashMap<Integer, Node>();
    private final Map<Integer, List<Node>> kids = new HashMap<Integer, List<Node>>();
    private final Map<Integer, int[]> entries = new HashMap<Integer, int[]>();

    private Y2Pdb(ByteBuffer data) throws IOException
    {
        d = data.order(ByteOrder.LITTLE_ENDIAN);
        if (d.capacity() < 28)
            throw new IOException("too short");
        pageLen = d.getInt(4);
        int ntables = d.getInt(8);
        if (pageLen < 512 || ntables < 0 || 28 + 16L * ntables > d.capacity())
            throw new IOException("bad header");
        for (int i = 0; i < ntables; i++) {
            int o = 28 + 16 * i;
            tables.put(d.getInt(o), new int[] { d.getInt(o + 8), d.getInt(o + 12) });
        }
        readArtists(); /* before tracks, which name their artist */
        readTracks();
        readTree();
        readEntries();
    }

    static Y2Pdb open(File pdb) throws IOException
    {
        RandomAccessFile f = new RandomAccessFile(pdb, "r");
        try {
            FileChannel ch = f.getChannel();
            ByteBuffer b;
            try {
                b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
            } catch (IOException e) {
                /* a filesystem that can't map: read it in instead */
                b = ByteBuffer.allocate((int) ch.size());
                while (b.hasRemaining() && ch.read(b) >= 0)
                    ;
                b.flip();
            }
            return new Y2Pdb(b);
        } catch (IndexOutOfBoundsException e) {
            throw new IOException("row outside the file");
        } finally {
            f.close();
        }
    }

    /** The children of a tree node (0 is the root), in rekordbox order. */
    List<Node> children(int parent)
    {
        List<Node> k = kids.get(parent);
        return k == null ? Collections.<Node>emptyList() : k;
    }

    Map<Integer, Node> nodes() { return tree; }

    int trackCount() { return trackRows.size(); }

    /** Track IDs of a playlist in rekordbox order; empty if none. */
    int[] entries(int playlistId)
    {
        int[] e = entries.get(playlistId);
        return e == null ? new int[0] : e;
    }

    /** A track's fields, decoded now; null if the tracks table has no such ID. */
    Track track(int id)
    {
        Integer r = trackRows.get(id);
        if (r == null)
            return null;
        Track t = new Track();
        String a = artists.get(d.getInt(r + 0x44));
        t.artist = a == null ? "" : a;
        t.duration = u16(r + 0x54);
        t.title = dstring(r + u16(r + 0x5E + 2 * 17));
        t.path = dstring(r + u16(r + 0x5E + 2 * 20));
        return t;
    }

    /* --- tables ---------------------------------------------------------- */

    private void readArtists() throws IOException
    {
        for (int r : rows(T_ARTISTS)) {
            int sub = u16(r);
            int aid = d.getInt(r + 4);
            int ofs = sub == 0x64 ? u16(r + 0x0A) : (d.get(r + 9) & 0xFF);
            artists.put(aid, dstring(r + ofs));
        }
    }

    private void readTracks() throws IOException
    {
        for (int r : rows(T_TRACKS))
            trackRows.put(d.getInt(r + 0x48), r);
    }

    private void readTree() throws IOException
    {
        for (int r : rows(T_TREE)) {
            Node n = new Node();
            n.parent = d.getInt(r);
            n.sort = d.getInt(r + 8);
            n.id = d.getInt(r + 0x0C);
            n.folder = d.getInt(r + 0x10) != 0;
            n.name = dstring(r + 0x14);
            tree.put(n.id, n);
        }
        for (Node n : tree.values()) {
            List<Node> k = kids.get(n.parent);
            if (k == null)
                kids.put(n.parent, k = new ArrayList<Node>());
            k.add(n);
        }
        Comparator<Node> bySort = new Comparator<Node>() {
            public int compare(Node a, Node b) {
                return a.sort < b.sort ? -1 : (a.sort == b.sort ? 0 : 1);
            }
        };
        for (List<Node> k : kids.values())
            Collections.sort(k, bySort); /* stable, like Python's sorted() */
    }

    private void readEntries() throws IOException
    {
        /* per playlist: (index << 32 | track id) pairs, sorted like Python's
         * tuple sort */
        Map<Integer, long[]> raw = new HashMap<Integer, long[]>();
        Map<Integer, Integer> fill = new HashMap<Integer, Integer>();
        for (int r : rows(T_ENTRIES)) {
            int pid = d.getInt(r + 8);
            long key = ((long) d.getInt(r) << 32) | (d.getInt(r + 4) & 0xFFFFFFFFL);
            long[] a = raw.get(pid);
            int n = fill.containsKey(pid) ? fill.get(pid) : 0;
            if (a == null || n == a.length)
                raw.put(pid, a = Arrays.copyOf(a == null ? new long[16] : a,
                                               a == null ? 16 : a.length * 2));
            a[n] = key;
            fill.put(pid, n + 1);
        }
        for (Map.Entry<Integer, long[]> e : raw.entrySet()) {
            int n = fill.get(e.getKey());
            long[] a = Arrays.copyOf(e.getValue(), n);
            Arrays.sort(a);
            int[] ids = new int[n];
            for (int i = 0; i < n; i++)
                ids[i] = (int) a[i];
            entries.put(e.getKey(), ids);
        }
    }

    /* --- pages and rows -------------------------------------------------- */

    /** Byte offsets of a table's live rows, in file order. */
    private List<Integer> rows(int table) throws IOException
    {
        List<Integer> out = new ArrayList<Integer>();
        int[] fl = tables.get(table);
        if (fl == null)
            return out;
        int idx = fl[0], last = fl[1];
        java.util.Set<Integer> seen = new java.util.HashSet<Integer>();
        while (seen.add(idx)) {
            long base = (long) idx * pageLen;
            if (base + pageLen > d.capacity())
                throw new IOException("page " + idx + " is past the end of the file");
            int b = (int) base;
            if (d.getInt(b + 0x08) == table && (d.get(b + 0x1B) & 0x40) == 0) {
                int small = d.get(b + 0x18) & 0xFF;
                int large = u16(b + 0x22);
                int n = (large > small && large != 0x1FFF) ? large : small;
                int heap = b + 0x28;
                for (int g = 0; g < (n + 15) / 16; g++) {
                    int gbase = b + pageLen - g * 0x24;
                    int present = u16(gbase - 4);
                    for (int i = 0; i < 16 && g * 16 + i < n; i++)
                        if ((present & (1 << i)) != 0)
                            out.add(heap + u16(gbase - 6 - 2 * i));
                }
            }
            if (idx == last)
                break;
            idx = d.getInt(b + 0x0C);
        }
        return out;
    }

    private int u16(int o) { return d.getShort(o) & 0xFFFF; }

    /** A DeviceSQL string at offset o. */
    private String dstring(int o)
    {
        int kind = d.get(o) & 0xFF;
        if ((kind & 1) != 0) { /* short ASCII; the length counts this byte */
            int n = kind >> 1;
            StringBuilder sb = new StringBuilder(Math.max(0, n - 1));
            for (int i = 1; i < n; i++) {
                int c = d.get(o + i) & 0xFF;
                sb.append(c < 0x80 ? (char) c : '\uFFFD');
            }
            return sb.toString();
        }
        int n = u16(o + 1);
        byte[] raw = new byte[Math.max(0, n - 4)];
        for (int i = 0; i < raw.length; i++)
            raw[i] = d.get(o + 4 + i);
        try {
            return new String(raw, kind == 0x90 ? "UTF-16LE" : "ISO-8859-1");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    /* --- command line: a listing for tests --------------------------------- */

    private static void walk(Y2Pdb db, int parent, String prefix, PrintStream out)
    {
        for (Node n : db.children(parent)) {
            String path = prefix.length() == 0 ? n.name : prefix + "/" + n.name;
            if (n.folder)
                walk(db, n.id, path, out);
            else
                out.println(path + "\t" + db.entries(n.id).length);
        }
    }

    /** java org.rockbox.Y2Pdb export.pdb: counts, then each playlist's path
     * and entry count in tree order. Exit 2 on a bad database. */
    public static void main(String[] args) throws Exception
    {
        Y2Pdb db;
        try {
            db = open(new File(args[0]));
        } catch (IOException e) {
            System.err.println("bad export.pdb: " + e.getMessage());
            System.exit(2);
            return;
        }
        PrintStream out = new PrintStream(System.out, true, "UTF-8");
        int playlists = 0, folders = 0;
        for (Node n : db.nodes().values()) {
            if (n.folder)
                folders++;
            else
                playlists++;
        }
        out.println("tracks=" + db.trackCount() + " playlists=" + playlists
                    + " folders=" + folders);
        walk(db, 0, "", out);
    }
}
