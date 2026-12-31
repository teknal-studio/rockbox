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
import org.rockbox.Y2CardState.Mount;

/** A native process belongs to one mount. Only a fresh process may bind
 * the next database or publish the next catalog, even after exit timeout. */
final class Y2PlaylistSync {
    private static final String TAG = "Y2PlaylistSync";
    static final String CARD = Y2CardState.CARD;
    private static final String EXPORT = CARD + "/PIONEER/rekordbox/export.pdb";
    static final String LIVE = "/storage/sdcard0/Rekordbox Playlists";
    private static final String LIVE_RAW = "/mnt/media_rw/sdcard0/Rekordbox Playlists";
    static final String ACTION_RETRY_START = "org.rockbox.Y2_RETRY_START";
    private static final long FAILED_SHOWN_MS = 2000;
    private static Y2PlaylistSync instance;
    private static volatile boolean syncing;
    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Y2CardState state;
    private boolean working, retiring, exited, recordingLoss, showing;
    private long workerToken;
    private boolean workerTimedOut;

    private Y2PlaylistSync(Context c) {
        ctx = c;
        state = new Y2CardState(c.getFilesDir());
    }

    static Y2CardState card() { return instance.state; }
    static boolean holdsStart() { return syncing; }

    static void start(Context c) {
        final Y2PlaylistSync s = instance = new Y2PlaylistSync(c);
        IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
        f.addAction(Intent.ACTION_MEDIA_CHECKING);
        f.addAction(Intent.ACTION_MEDIA_SHARED);
        f.addAction(Intent.ACTION_MEDIA_EJECT);
        f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        f.addAction(Intent.ACTION_MEDIA_REMOVED);
        f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        f.addDataScheme("file");
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                String path = i.getData() == null ? null : i.getData().getPath();
                if (Intent.ACTION_MEDIA_SHARED.equals(i.getAction())) {
                    // The cable can disconnect before either volume comes back.
                    // Retire the old mount now, without recording a card loss.
                    if (CARD.equals(path) || ("/storage/sdcard0".equals(path) && s.state.mounted())) {
                        s.state.observe(Mount.SHARED);
                        s.state.catalog = false;
                    }
                } else if (Intent.ACTION_MEDIA_CHECKING.equals(i.getAction())) {
                    if (CARD.equals(path)) s.check();
                } else if ("android.intent.action.UMS_DISCONNECTED".equals(i.getAction())
                        || Intent.ACTION_MEDIA_MOUNTED.equals(i.getAction())) {
                    if (path == null || CARD.equals(path) || "/storage/sdcard0".equals(path))
                        s.check();
                } else if (Intent.ACTION_MEDIA_UNMOUNTED.equals(i.getAction())
                        && s.state.beforeMountCheck()) {
                    // Android can broadcast the same pre-check state we sampled.
                    return;
                } else if (s.state.lose(path, Y2DiskMode.sharing())) {
                    s.removed();
                }
            }
        };
        c.registerReceiver(receiver, f);
        c.registerReceiver(receiver, new IntentFilter("android.intent.action.UMS_DISCONNECTED"));
        s.check();
    }

    private void check() {
        if (retiring || Y2RockboxHandover.handingOver() || Y2DiskMode.holdsStart()
                || !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return;
        String status = Environment.getStorageState(new File(CARD));
        Mount next;
        if (Environment.MEDIA_MOUNTED.equals(status)
                || Environment.MEDIA_MOUNTED_READ_ONLY.equals(status))
            next = Mount.MOUNTED;
        else if (Environment.MEDIA_CHECKING.equals(status)) next = Mount.CHECKING;
        else if (Environment.MEDIA_SHARED.equals(status)) next = Mount.SHARED;
        else if (Environment.MEDIA_UNMOUNTED.equals(status) && state.beforeMountCheck())
            next = Mount.PENDING;
        else next = Mount.ABSENT;

        if ((next == Mount.ABSENT || (state.mounted() && next == Mount.CHECKING))
                && state.lose(CARD, Y2DiskMode.sharing())) {
            removed();
            return;
        }
        if (!state.observe(next)) return;
        syncing = true;
        if (Y2StartGate.SHARED.occupied()) retire();
        else prepare();
    }

    private void removed() {
        boolean used = Y2StartGate.SHARED.occupied();
        if (used) RockboxService.stopForCardLoss();
        syncing = true;
        state.catalog = false;
        if (showing) Y2PlaylistSyncActivity.hide();
        showing = false;
        // The loss marker outlives both a timed-out native exit and a quick
        // A -> B swap. Do not wait for private storage on the receiver.
        if (!recordingLoss) {
            recordingLoss = true;
            new Thread(new Runnable() {
                public void run() {
                    try { state.recordLoss(); }
                    catch (java.io.IOException e) { Log.e(TAG, "cannot record removal", e); }
                    main.post(new Runnable() {
                        public void run() {
                            recordingLoss = false;
                            if (retiring) endAfterLoss();
                            else if (working && workerTimedOut) Y2RockboxHandover.abandonWorker();
                            else prepare();
                        }
                    });
                }
            }, "Y2CardLoss").start();
        }
        // USB may already own the pending exit. Never replace its callback.
        if (used && !Y2RockboxHandover.handingOver()) retire();
        if (!used && working) {
            final long cancelled = workerToken;
            main.postDelayed(new Runnable() {
                public void run() {
                    if (!working || workerToken != cancelled) return;
                    workerTimedOut = true;
                    if (!recordingLoss) Y2RockboxHandover.abandonWorker();
                }
            }, Y2RockboxHandover.EXIT_TIMEOUT_MS);
        }
    }

    private void retire() {
        if (retiring) return;
        retiring = true;
        Y2RockboxHandover.exitForCard(new Runnable() {
            public void run() {
                exited = true;
                endAfterLoss();
            }
        });
    }

    private void endAfterLoss() {
        if (exited && !recordingLoss) Y2RockboxHandover.endCardProcess();
    }

    // Single worker. If its token expires, only the latest state is prepared.
    private void prepare() {
        if (working || recordingLoss || retiring || Y2RockboxHandover.handingOver()) return;
        working = true;
        workerTimedOut = false;
        final long token = workerToken = state.generation();
        new Thread(new Runnable() {
            public void run() {
                boolean ready = false;
                try {
                    String id = state.isCurrent(token)
                            ? Y2CardState.cardId(new File("/sys/class/mmc_host")) : null;
                    state.prepare(id);
                    if (state.isCurrent(token)) ready = sync(token, id);
                } catch (RuntimeException e) {
                    Log.e(TAG, "card preparation failed", e);
                    state.reset = true;
                }
                final boolean catalog = ready;
                main.post(new Runnable() {
                    public void run() {
                        if (state.generation() != token) {
                            working = false;
                            prepare();
                            return;
                        }
                        state.catalog = catalog;
                        finish(!showing || catalog);
                    }
                });
            }
        }, "Y2PlaylistSync").start();
    }

    private boolean sync(final long token, String id) {
        File raw = new File(LIVE_RAW);
        File live = raw.getParentFile().canWrite() ? raw : new File(LIVE);
        Y2PlaylistStore store = new Y2PlaylistStore(new File(EXPORT), live,
                new File(ctx.getFilesDir(), "playlists.stamp"), id, state, token);
        return store.sync(new Y2PlaylistStore.Observer() {
            public void rebuilding() {
                main.post(new Runnable() {
                    public void run() {
                        if (!state.isCurrent(token)) return;
                        showing = true;
                        Y2PlaylistSyncActivity.show(ctx);
                    }
                });
            }
            public void playlistWritten(final int done, final int total) {
                main.post(new Runnable() {
                    public void run() {
                        if (state.isCurrent(token)) Y2PlaylistSyncActivity.progress(done, total);
                    }
                });
            }
        }, false, false);
    }

    private void finish(boolean ok) {
        if (ok) {
            if (showing) Y2PlaylistSyncActivity.hide();
            restartRockbox();
        } else {
            Y2PlaylistSyncActivity.failed();
            main.postDelayed(new Runnable() {
                public void run() {
                    Y2PlaylistSyncActivity.hide();
                    restartRockbox();
                }
            }, FAILED_SHOWN_MS);
        }
    }

    private void restartRockbox() {
        showing = working = false;
        if (workerToken != state.generation()) {
            prepare();
            return;
        }
        syncing = false;
        ctx.sendBroadcast(new Intent(ACTION_RETRY_START));
        Y2DiskMode.retryShare();
    }
}
