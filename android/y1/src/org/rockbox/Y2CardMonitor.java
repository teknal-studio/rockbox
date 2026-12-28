/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.rockbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import java.io.File;

/** The service observes the slot even before Rockbox is ready. Playlist
 * sync registers first, so it can claim a changed export before we scan. */
final class Y2CardMonitor extends BroadcastReceiver {
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Y2CardMonitor instance;
    private final Y2CardState state = new Y2CardState();
    private final long[] snapshot = new long[7];
    private final String filesDir;
    private boolean loaded;

    private static native void nativeCardState(long generation, boolean mounted, String filesDir);
    private static native void nativeDatabaseStatus(long[] out);
    private static native boolean nativeBusy();

    private Y2CardMonitor(Context context) {
        filesDir = context.getFilesDir().getAbsolutePath();
    }

    static void start(Context context) {
        instance = new Y2CardMonitor(context);
        IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
        f.addAction(Intent.ACTION_MEDIA_CHECKING);
        f.addAction(Intent.ACTION_MEDIA_EJECT);
        f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        f.addAction(Intent.ACTION_MEDIA_REMOVED);
        f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        f.addAction(Intent.ACTION_MEDIA_SHARED);
        f.addDataScheme("file");
        context.registerReceiver(instance, f);
    }

    static void stop(Context context) {
        if (instance == null) return;
        suspend();
        context.unregisterReceiver(instance);
        instance = null;
    }

    static void libraryLoaded() {
        main.post(new Runnable() {
            public void run() {
                if (instance == null) return;
                instance.loaded = true;
                recheck();
            }
        });
    }

    public void onReceive(Context c, Intent i) {
        if (i.getData() == null) return;
        String path = i.getData().getPath();
        if (!Y2PlaylistSync.CARD.equals(path) && !"/storage/sdcard0".equals(path))
            return;
        if (Intent.ACTION_MEDIA_MOUNTED.equals(i.getAction()))
            recheck();
        else
            suspend();
    }

    static void recheck() {
        if (instance == null || !instance.loaded) return;
        String card = Environment.getStorageState(new File(Y2PlaylistSync.CARD));
        instance.change((Environment.MEDIA_MOUNTED.equals(card)
                    || Environment.MEDIA_MOUNTED_READ_ONLY.equals(card))
                && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())
                && !Y2DiskMode.holdsStart() && !Y2PlaylistSync.holdsStart()
                && !Y2RockboxHandover.handingOver());
    }

    static boolean isCurrent(long mount) {
        return instance != null && instance.state.mounted && instance.state.generation == mount;
    }

    static void suspend() {
        if (instance != null) instance.change(false);
    }

    static boolean draining() {
        return instance != null && instance.loaded && nativeBusy();
    }

    private void change(boolean available) {
        if (!state.change(available)) return;
        main.removeCallbacks(poll);
        main.removeCallbacks(hideFailure);
        Y2DatabaseOverlay.render(state);
        nativeCardState(state.generation, available, filesDir);
        if (!available) RockboxYesno.dismissCardPrompt();
    }

    /* Native threads only post. A delayed post reads today's snapshot. */
    static void changed() {
        main.post(new Runnable() {
            public void run() {
                if (instance != null && instance.state.mounted)
                    instance.poll.run();
            }
        });
    }

    private final Runnable poll = new Runnable() {
        public void run() {
            main.removeCallbacks(this);
            main.removeCallbacks(hideFailure);
            nativeDatabaseStatus(snapshot);
            state.progress(snapshot);
            Y2DatabaseOverlay.render(state);
            if (state.phase == Y2CardState.SCANNING || state.phase == Y2CardState.INDEXING)
                main.postDelayed(this, 200);
            else if (state.phase == Y2CardState.FAILED)
                main.postDelayed(hideFailure, 2000);
        }
    };

    private final Runnable hideFailure = new Runnable() {
        public void run() {
            state.hide();
            Y2DatabaseOverlay.render(state);
        }
    };

    static void hideProgress() {
        if (instance == null) return;
        final Y2CardMonitor m = instance;
        final long attempt = m.state.attempt;
        main.post(new Runnable() {
            public void run() {
                if (instance == m && m.state.attempt == attempt) {
                    m.state.hide();
                    Y2DatabaseOverlay.render(m.state);
                }
            }
        });
    }
}
