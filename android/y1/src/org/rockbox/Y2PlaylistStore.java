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
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;

/** A single worker stages and publishes the mirror before native startup.
 * Only verified output can be reused or discarded. No filesystem operation
 * holds the card receiver's lock. */
final class Y2PlaylistStore
{
    static final int GENERATOR_VERSION = 3;
    static volatile String lastError;

    interface Observer extends Y2PlaylistWriter.Progress {
        void rebuilding();
    }

    private final File pdb, live, stampFile;
    private final String owner;
    private final Y2CardState state;
    private final long token;
    private final byte[] buffer = new byte[32768];

    Y2PlaylistStore(File pdb, File live, File stampFile, String owner,
                    Y2CardState state, long token) {
        this.pdb = pdb;
        this.live = live;
        this.stampFile = stampFile;
        this.owner = owner;
        this.state = state;
        this.token = token;
    }

    private void check() throws IOException {
        if (!state.isCurrent(token)) throw new IOException("card changed");
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static String hex(MessageDigest hash) {
        StringBuilder result = new StringBuilder();
        for (byte b : hash.digest()) {
            result.append(Character.forDigit((b & 255) >> 4, 16));
            result.append(Character.forDigit(b & 15, 16));
        }
        return result.toString();
    }

    private void read(File file, MessageDigest hash, FileOutputStream copy) throws IOException {
        check();
        long remaining = file.length();
        check();
        FileInputStream in = new FileInputStream(file);
        try {
            for (;;) {
                check();
                int n = in.read(buffer);
                check();
                if (n < 0) break;
                if (n == 0 || n > remaining) throw new IOException("file changed");
                hash.update(buffer, 0, n);
                if (copy != null) copy.write(buffer, 0, n);
                remaining -= n;
            }
            if (remaining != 0) throw new IOException("short read");
        } finally { in.close(); }
    }

    private String stamp(FileOutputStream copy) throws IOException {
        check();
        long size = pdb.length();
        check();
        long time = pdb.lastModified();
        MessageDigest hash = digest();
        read(pdb, hash, copy);
        return owner + ":" + size + ":" + time + ":" + GENERATOR_VERSION + ":" + hex(hash);
    }

    // A digest of the sorted manifest (entry type, name and content digest)
    // also detects extra files and empty folders. Never follow a link.
    private String manifest(File dir) throws IOException {
        check();
        if (!new File(dir.getAbsoluteFile().getParentFile().getCanonicalFile(), dir.getName())
                .equals(dir.getCanonicalFile()))
            throw new IOException("unexpected playlist directory link");
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("unreadable playlist folder");
        Arrays.sort(files);
        MessageDigest hash = digest();
        File parent = dir.getCanonicalFile();
        for (File f : files) {
            check();
            boolean folder = f.isDirectory();
            if (!folder && !new File(parent, f.getName()).equals(f.getCanonicalFile()))
                throw new IOException("unexpected playlist link");
            hash.update((byte)(folder ? 1 : 0));
            hash.update(f.getName().getBytes("UTF-8"));
            hash.update((byte)0);
            if (folder) hash.update(manifest(f).getBytes("US-ASCII"));
            else {
                MessageDigest content = digest();
                read(f, content, null);
                hash.update(hex(content).getBytes("US-ASCII"));
            }
        }
        return hex(hash);
    }

    private static void preserve(File tree, File live) throws IOException {
        if (tree.exists() && !tree.renameTo(new File(live.getPath() + ".saved-" + UUID.randomUUID())))
            throw new IOException("cannot preserve " + tree);
    }

    private boolean matches(String previous, String stamp) throws IOException {
        return owner != null && previous != null && live.isDirectory()
                && previous.startsWith(stamp + " ") && previous.endsWith(" ok")
                && previous.equals(stamp + " " + manifest(live) + " ok");
    }

    private boolean needed() throws IOException {
        String previous = readLine(stampFile);
        String want = stamp(null);
        return owner == null || (!(want + " failed").equals(previous) && !matches(previous, want));
    }

    boolean sync(final Observer observer, boolean force, boolean times) {
        File fresh = new File(live.getPath() + ".new");
        File old = new File(live.getPath() + ".old");
        File local = new File(stampFile.getPath() + ".pdb");
        String want = null;
        boolean moved = false, installed = false;
        try {
            check();
            if (!pdb.isFile()) return false;
            String previous = readLine(stampFile);
            want = stamp(null);
            if (!force && owner != null) {
                if ((want + " failed").equals(previous)) return false;
                if (matches(previous, want)) return state.isCurrent(token);
            }
            check();
            observer.rebuilding();
            if (!live.exists() && old.exists() && !old.renameTo(live))
                throw new IOException("cannot restore previous tree");
            preserve(fresh, live);
            preserve(old, live);
            // Map only a private copy. Removal during a mapped read of the
            // removable volume could otherwise terminate the process.
            FileOutputStream out = new FileOutputStream(local);
            try {
                if (!want.equals(stamp(out))) throw new IOException("export changed");
            } finally { out.close(); }
            check();
            Y2PlaylistWriter.write(Y2Pdb.open(local), fresh, Y2CardState.CARD, times,
                    new Y2PlaylistWriter.Progress() {
                        public void playlistWritten(int done, int total) {
                            if (!state.isCurrent(token)) throw new IllegalStateException("card changed");
                            observer.playlistWritten(done, total);
                        }
                    });
            String record = want + " " + manifest(fresh) + " ok";
            check();
            if (live.exists()) {
                if (!live.renameTo(old)) throw new IOException("cannot retire old playlists");
                moved = true;
            }
            check();
            if (!fresh.renameTo(live)) throw new IOException("cannot install playlists");
            installed = true;
            check();
            writeStamp(stampFile, record);
            check();
            if (moved) {
                // Check the retired tree itself, including additions since
                // the last sync. A legacy stamp grants no right to delete.
                if (previous != null && old.isDirectory()
                        && previous.endsWith(" " + manifest(old) + " ok"))
                    delete(old);
                else preserve(old, live);
            }
            lastError = null;
            return state.isCurrent(token);
        } catch (Exception e) {
            lastError = e.toString();
            if (installed) live.renameTo(fresh);
            if (moved && !live.exists()) old.renameTo(live);
            // An interrupted write has no verified manifest. Quarantine
            // it just like unknown leftovers from a previous process.
            try { preserve(fresh, live); }
            catch (IOException ignored) { /* leave it in place for recovery */ }
            try {
                if (state.isCurrent(token) && want != null) writeStamp(stampFile, want + " failed");
                else if (installed) stampFile.delete();
            } catch (IOException ignored) { /* eligibility requires a matching manifest */ }
            return false;
        } finally { local.delete(); }
    }

    private static void delete(File f)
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
        final Y2CardState state = new Y2CardState(stamp.getParentFile());
        state.observe(Y2CardState.Mount.MOUNTED);
        Y2PlaylistStore store = new Y2PlaylistStore(pdb, live, stamp, "host", state, state.generation());
        boolean times = false;
        int failAfter = -1;
        for (int i = 3; i < args.length; i++) {
            if ("--times".equals(args[i])) {
                times = true;
            } else if ("--fail-after".equals(args[i])) {
                failAfter = Integer.parseInt(args[++i]);
            } else if ("--check".equals(args[i])) {
                System.out.println(store.needed() ? "needed" : "current");
                return;
            }
        }
        final boolean eject = Arrays.asList(args).contains("--eject");
        final int limit = failAfter;
        final long start = System.currentTimeMillis();
        Observer p = new Observer() {
            public void rebuilding() {}
            public void playlistWritten(int done, int total) {
                if (eject && done == total) state.lose(Y2CardState.CARD, false);
                if (limit >= 0 && done > limit)
                    throw new IllegalStateException("failure injected after " + limit);
            }
        };
        boolean ok = store.sync(p, true, times);
        System.out.println((ok ? "synced" : "not synced (" + lastError + ")") + " in "
                           + (System.currentTimeMillis() - start) + " ms");
        System.exit(ok ? 0 : 1);
    }
}
