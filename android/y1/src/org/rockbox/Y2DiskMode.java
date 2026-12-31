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
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.util.Log;
import java.io.File;
import java.lang.reflect.Method;

/**
 * Innioasis Y2: USB disk mode, like an iPod. Plugged into a USB host (a CDJ,
 * a computer), the Y2 shares its storage by itself, with no "Turn on USB
 * storage" screen to press, and shows Y2DiskModeActivity meanwhile.
 *
 * Rockbox can't keep running without its storage: it reads fonts and theme
 * images from their files as it goes, and falls back to its tiny built-in
 * font and default theme when they vanish. So before sharing, Rockbox exits
 * cleanly (SYS_REBOOT through the Y2's native Stop key: it saves its settings
 * and resume point and returns from main()). Its native state can't start
 * again in the same process, so this process ends once the storage is
 * shared; Android restarts Rockbox, the home app, which waits for the
 * storage (RockboxService.startService) behind this screen and starts fresh
 * once Android has mounted it again after the unplug.
 *
 * Android only shares a volume that is mounted, and after sharing it checks
 * the card again, about 16 s for a 512 GB exFAT card. A share asked for
 * meanwhile fails and confuses MountService, so sharing waits until every
 * volume is mounted, and is tried again after each mount while a host is
 * still there.
 */
final class Y2DiskMode
{
    private static final String TAG = "Y2DiskMode";
    private static final String[] VOLUMES = { "/storage/sdcard0", "/storage/sdcard1" };
    /* let the USB connection settle before sharing */
    private static final long SETTLE_MS = 1000;
    /* this process ends once MountService has shared the storage (checked
     * this often), or after END_PROCESS_MAX_MS whatever happened: ending it
     * earlier lets Android restart Rockbox while the storage is still
     * mounted, only for the share to stop it again */
    private static final long END_PROCESS_MS = 300;
    private static final long END_PROCESS_MAX_MS = 10000;
    private long endProcessSince = 0;

    private static Y2DiskMode instance;

    private final Context ctx;
    private final StorageManager sm;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean hostConnected = false;
    private boolean exitRequested = false;
    private boolean shared;

    private final Runnable tryShare = new Runnable() {
        public void run() { share(); }
    };

    private final Runnable endProcess = new Runnable() {
        public void run() {
            long now = System.currentTimeMillis();
            if (endProcessSince == 0)
                endProcessSince = now;
            boolean waiting = (hostConnected || usbMassStorageConnected())
                    && !homeAway()
                    && now - endProcessSince < END_PROCESS_MAX_MS;
            if (waiting) {
                handler.postDelayed(this, END_PROCESS_MS);
                return;
            }
            Y2RockboxHandover.endProcess();
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            Log.d(TAG, action + " " + intent.getData());
            if ("android.intent.action.UMS_CONNECTED".equals(action)) {
                hostConnected = true;
                schedule();
            } else if ("android.intent.action.UMS_DISCONNECTED".equals(action)) {
                hostConnected = false;
                shared = false;
                handler.removeCallbacks(tryShare);
                /* unplugged before sharing: Rockbox may have exited already,
                 * and ending the process restarts it */
                if (exitRequested && !usbMassStorageEnabled())
                    handler.postDelayed(endProcess, END_PROCESS_MS);
            } else if (Intent.ACTION_MEDIA_SHARED.equals(action)) {
                shared = true;
                /* shared, also by a share that was still under way when
                 * this process started: cover Rockbox while it waits */
                Y2DiskModeActivity.show(ctx);
            } else if (Intent.ACTION_MEDIA_MOUNTED.equals(action)) {
                /* a volume finished checking: share now if the host waited */
                if (hostConnected || usbMassStorageConnected())
                    schedule();
                /* storage is back: Rockbox starts (startService), and the
                 * screen goes */
                else if (homeMounted())
                    Y2DiskModeActivity.hide();
            }
        }
    };

    Y2DiskMode(Context context)
    {
        ctx = context;
        sm = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
        instance = this;
    }

    /* With ADB off (a release ROM), Android's system UI opens its own
     * full-screen "Turn on USB storage" / "USB storage in use" screen for a
     * USB host and when the storage is shared, on top of Y2DiskModeActivity.
     * Nothing else on the Y2 uses that screen, so it is switched off (the
     * setting is kept across restarts; a flash resets it). Rockbox runs as
     * the system user, which may change another package's components. */
    private void disableAndroidUsbScreen()
    {
        try {
            ctx.getPackageManager().setComponentEnabledSetting(
                    new ComponentName("com.android.systemui",
                            "com.android.systemui.usb.UsbStorageActivity"),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Exception e) {
            Log.e(TAG, "Android's USB storage screen stays on", e);
        }
    }

    void start()
    {
        disableAndroidUsbScreen();
        IntentFilter usb = new IntentFilter();
        usb.addAction("android.intent.action.UMS_CONNECTED");
        usb.addAction("android.intent.action.UMS_DISCONNECTED");
        ctx.registerReceiver(receiver, usb);
        IntentFilter media = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
        media.addAction(Intent.ACTION_MEDIA_SHARED);
        media.addDataScheme("file");
        ctx.registerReceiver(receiver, media);
        /* restarted while shared (the usual case, see above) or plugged in
         * while Rockbox was down */
        if (usbMassStorageEnabled() || homeAway())
            Y2DiskModeActivity.show(ctx);
        hostConnected = usbMassStorageConnected();
        if (hostConnected)
            schedule();
    }

    private void schedule()
    {
        handler.removeCallbacks(tryShare);
        handler.postDelayed(tryShare, SETTLE_MS);
    }

    private void share()
    {
        if (exitRequested)
            return;
        /* a playlist sync is reading the card or swapping the tree, and
         * sharing ends this process: share when it's done (retryShare) */
        if (Y2PlaylistSync.holdsStart()) {
            Log.d(TAG, "playlist sync running, sharing after it");
            return;
        }
        if (!(hostConnected || usbMassStorageConnected())) {
            Log.d(TAG, "host gone, not sharing");
            return;
        }
        if (usbMassStorageEnabled()) {
            Y2DiskModeActivity.show(ctx);
            return;
        }
        for (String v : VOLUMES) {
            String state = Environment.getStorageState(new File(v));
            /* no card is fine; anything else waits for MEDIA_MOUNTED */
            if (!Environment.MEDIA_MOUNTED.equals(state)
                    && !Environment.MEDIA_REMOVED.equals(state)
                    && !Environment.MEDIA_UNKNOWN.equals(state)) {
                Log.d(TAG, "waiting for " + v + " (" + state + ")");
                return;
            }
        }
        Y2DiskModeActivity.show(ctx);
        exitRequested = true;
        Y2RockboxHandover.exitThen(new Runnable() {
            public void run() { shareAndEnd(); }
        });
    }

    private void shareAndEnd()
    {
        if (hostConnected || usbMassStorageConnected()) {
            Log.d(TAG, "sharing storage with the USB host");
            shared = true;
            call("enableUsbMassStorage");
        }
        /* Rockbox's native state can't start twice in one process */
        if (Y2StartGate.SHARED.processUsed())
            handler.postDelayed(endProcess, END_PROCESS_MS);
        else
            exitRequested = false;
    }

    /** Y2PlaylistSync, when a sync ends: share now if a host waited. */
    static void retryShare()
    {
        Y2DiskMode d = instance;
        if (d != null && (d.hostConnected || d.usbMassStorageConnected()))
            d.schedule();
    }

    /** RockboxService: a USB host is plugged in, so the storage is about to
     * be shared (or is): don't start Rockbox now, only to stop it again. */
    static boolean holdsStart()
    {
        Y2DiskMode d = instance;
        return d != null && (d.exitRequested || d.usbMassStorageConnected());
    }

    /** Read only the receiver's cached state on the urgent eject path. */
    static boolean sharing() {
        return instance != null && instance.shared;
    }

    /* Rockbox's home is shared over USB */
    private static boolean homeAway()
    {
        return Environment.MEDIA_SHARED.equals(Environment.getExternalStorageState());
    }

    private static boolean homeMounted()
    {
        return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState());
    }

    private boolean usbMassStorageConnected()
    {
        Object r = call("isUsbMassStorageConnected");
        return r instanceof Boolean && (Boolean) r;
    }

    private boolean usbMassStorageEnabled()
    {
        Object r = call("isUsbMassStorageEnabled");
        return r instanceof Boolean && (Boolean) r;
    }

    /* StorageManager's USB mass storage calls are hidden API in Android 4.4;
     * Rockbox runs as the system user, which holds MOUNT_UNMOUNT_FILESYSTEMS */
    private Object call(String name)
    {
        try {
            Method m = StorageManager.class.getMethod(name);
            return m.invoke(sm);
        } catch (Exception e) {
            Log.e(TAG, name + " failed", e);
            return null;
        }
    }
}
