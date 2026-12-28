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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.File;

/**
 * Innioasis Y2: keeps Rockbox's Playlists menu in step with the card's
 * rekordbox export, by itself.
 *
 * Whenever the card is mounted (at boot, after USB disk mode, or put in
 * while Rockbox runs), the export's stamp is compared with the last sync
 * (Y2PlaylistStore). Only a new export syncs: the sync screen covers
 * Rockbox, Rockbox steps aside (Y2RockboxHandover), the playlist tree is
 * rebuilt on internal storage on a background thread and swapped in, and
 * Rockbox starts fresh with it. The card is only read, never written.
 */
final class Y2PlaylistSync
{
    private static final String TAG = "Y2PlaylistSync";
    static final String CARD = "/storage/sdcard1";
    private static final String EXPORT = CARD + "/PIONEER/rekordbox/export.pdb";
    /* the tree Rockbox's playlist catalog shows (defaults.cfg) */
    static final String LIVE = "/storage/sdcard0/Rekordbox Playlists";
    /* the same folder through the raw mount, which skips FUSE, if this
     * process may write there */
    private static final String LIVE_RAW = "/mnt/media_rw/sdcard0/Rekordbox Playlists";
    /* RockboxService retries a postponed start on this */
    static final String ACTION_RETRY_START = "org.rockbox.Y2_RETRY_START";
    private static final long FAILED_SHOWN_MS = 2000;

    private static volatile boolean syncing = false;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Y2PlaylistSync(Context c) { ctx = c; }

    /** RockboxService.onCreate on the Y2, before Rockbox's start. */
    static void start(Context c)
    {
        final Y2PlaylistSync s = new Y2PlaylistSync(c);
        IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
        f.addDataScheme("file");
        c.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context x, Intent i) {
                if (i.getData() != null && CARD.equals(i.getData().getPath()))
                    s.check();
            }
        }, f);
        s.check(); /* the card may already be mounted */
    }

    /** RockboxService: true while a sync is pending or running, so
     * Rockbox doesn't start only to be stopped again. */
    static boolean holdsStart() { return syncing; }

    private File stampFile() { return new File(ctx.getFilesDir(), "playlists.stamp"); }

    private void check()
    {
        if (syncing || Y2DiskMode.holdsStart())
            return; /* disk mode owns the storage; the next mount checks again */
        File pdb = new File(EXPORT);
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getStorageState(new File(CARD)))
                || !pdb.isFile() || !Y2PlaylistStore.needsSync(pdb, stampFile()))
            return;
        Log.d(TAG, "new rekordbox export, syncing playlists");
        syncing = true;
        Y2PlaylistSyncActivity.show(ctx);
        Y2RockboxHandover.exitThen(new Runnable() {
            public void run() {
                new Thread(new Runnable() {
                    public void run() { sync(); }
                }, "Y2PlaylistSync").start();
            }
        });
    }

    /* on the background thread */
    private void sync()
    {
        File pdb = new File(EXPORT);
        File raw = new File(LIVE_RAW).getParentFile();
        File live = raw != null && raw.canWrite() ? new File(LIVE_RAW) : new File(LIVE);
        Y2PlaylistWriter.Progress p = new Y2PlaylistWriter.Progress() {
            public void playlistWritten(final int done, final int total) {
                main.post(new Runnable() {
                    public void run() { Y2PlaylistSyncActivity.progress(done, total); }
                });
            }
        };
        long start = System.currentTimeMillis();
        /* no file times: the Y2's storage doesn't keep them; the .order
         * files carry the rekordbox order (Y2PlaylistWriter) */
        boolean ok = Y2PlaylistStore.sync(pdb, live, CARD, false, stampFile(), p);
        Log.i(TAG, (ok ? "synced" : "not synced: " + Y2PlaylistStore.lastError)
                   + " to " + live + " in " + (System.currentTimeMillis() - start) + " ms");
        final boolean done = ok;
        main.post(new Runnable() {
            public void run() { finish(done); }
        });
    }

    private void finish(boolean ok)
    {
        if (ok) {
            Y2PlaylistSyncActivity.hide();
            restartRockbox();
        } else {
            Y2PlaylistSyncActivity.failed();
            main.postDelayed(new Runnable() {
                public void run() {
                    /* it swallows the keys: Rockbox behind it is unusable */
                    Y2PlaylistSyncActivity.hide();
                    restartRockbox();
                }
            }, FAILED_SHOWN_MS);
        }
    }

    private void restartRockbox()
    {
        syncing = false;
        /* Rockbox ran before the sync: a fresh process picks up the new
         * tree. It never ran: let its postponed start go ahead. */
        if (!Y2RockboxHandover.endProcess()) {
            ctx.sendBroadcast(new Intent(ACTION_RETRY_START));
            /* a USB host plugged in during the sync waited for it; a
             * fresh process shares by itself */
            Y2DiskMode.retryShare();
            Y2CardMonitor.recheck();
        }
    }
}
