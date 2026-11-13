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

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Innioasis Y2: the screen shown while the storage is shared over USB (see
 * Y2DiskMode), like an iPod's disk mode. Rockbox isn't running meanwhile;
 * this covers the screen and swallows the buttons.
 *
 * It shows one of a few reminders to eject first (the next one each time),
 * a light that blinks while the host reads or writes the storage, and "Safe
 * to unplug" once the host has ejected it. Y2DiskMode closes it once the
 * storage is mounted again after the unplug.
 */
public class Y2DiskModeActivity extends Activity
{
    private static final String[] PHRASES = {
        "NO UNPLANNED DROPS",
        "WE'RE STILL CONNECTED BABE",
        "DON'T GHOST YOUR FILESYSTEM",
        "PLEASE DISCONNECT RESPONSIBLY",
    };
    private static final String SUBTITLE = "Eject before Unplugging";

    /* the USB mass storage function's backing files: set while a volume is
     * shared, emptied when the host ejects it */
    private static final String[] LUNS = {
        "/sys/class/android_usb/android0/f_mass_storage/lun/file",
        "/sys/class/android_usb/android0/f_mass_storage/lun1/file",
    };
    private static final long POLL_MS = 150;
    /* the light stays on this long after the last read or write */
    private static final long LIGHT_MS = 300;

    private static Y2DiskModeActivity current;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView title, subtitle, light;
    private long lastIo = -1, lastIoTime = 0;
    private boolean ejected = false;
    private Boolean lightShown = null;

    static void show(Context ctx)
    {
        Intent i = new Intent(ctx, Y2DiskModeActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                   | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ctx.startActivity(i);
    }

    static void hide()
    {
        Y2DiskModeActivity a = current;
        if (a != null)
            a.finish();
    }

    private final Runnable poll = new Runnable() {
        public void run() {
            update();
            handler.postDelayed(this, POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle state)
    {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                             WindowManager.LayoutParams.FLAG_FULLSCREEN);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.BLACK);
        box.setPadding(24, 0, 24, 0);
        title = line(nextPhrase(), 30, true);
        subtitle = line(SUBTITLE, 20, false);
        light = line("", 16, false);
        light.setPadding(0, 40, 0, 0);
        box.addView(title);
        box.addView(subtitle);
        box.addView(light);
        setContentView(box);
        current = this;
    }

    /* the next reminder, a different one each connection. The screen comes
     * up twice per connection (before and after Rockbox's process restarts,
     * see Y2DiskMode), so a pick from the last minute is kept. */
    private String nextPhrase()
    {
        SharedPreferences p = getSharedPreferences("y2_disk_mode", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        int i = p.getInt("phrase", -1);
        if (now - p.getLong("picked", 0) > 60 * 1000) {
            i++;
            p.edit().putInt("phrase", i).putLong("picked", now).commit();
        }
        return PHRASES[Math.abs(i) % PHRASES.length];
    }

    private TextView line(String text, int sp, boolean bold)
    {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 8, 0, 8);
        return t;
    }

    private void update()
    {
        String[] devs = sharedDevices();
        boolean shared = devs.length > 0;
        if (!shared) {
            /* every volume the host had is gone: it ejected them */
            if (!ejected && lastIo >= 0) {
                ejected = true;
                title.setText("SAFE TO UNPLUG");
                subtitle.setText("Ejected. Unplug whenever you like.");
                light.setText("");
            }
            return;
        }
        long io = 0;
        for (String d : devs)
            io += ioCount(d);
        long now = System.currentTimeMillis();
        if (lastIo >= 0 && io != lastIo)
            lastIoTime = now;
        lastIo = io;
        boolean busy = now - lastIoTime < LIGHT_MS;
        /* repaint only on a change: the poll runs several times a second */
        if (lightShown != null && lightShown == busy)
            return;
        lightShown = busy;
        light.setText(busy ? "\u25CF  USB DATA ACTIVE" : "\u25CB  USB DATA IDLE");
        light.setTextColor(busy ? Color.WHITE : Color.GRAY);
    }

    /* the block devices (e.g. /dev/block/vold/179:97) shared right now */
    private static String[] sharedDevices()
    {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (String lun : LUNS) {
            String f = readLine(lun);
            if (f != null && f.length() > 0)
                out.add(f);
        }
        return out.toArray(new String[0]);
    }

    /* sectors read plus written on a block device, from its sysfs stat */
    private static long ioCount(String dev)
    {
        String name = dev.substring(dev.lastIndexOf('/') + 1); /* "179:97" */
        String stat = readLine("/sys/dev/block/" + name + "/stat");
        if (stat == null)
            return 0;
        String[] f = stat.trim().split("\\s+");
        try {
            return Long.parseLong(f[2]) + Long.parseLong(f[6]);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String readLine(String path)
    {
        try {
            BufferedReader r = new BufferedReader(new FileReader(path));
            try {
                String s = r.readLine();
                return s == null ? "" : s.trim();
            } finally {
                r.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onResume()
    {
        super.onResume();
        handler.post(poll);
    }

    @Override
    protected void onPause()
    {
        handler.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onDestroy()
    {
        if (current == this)
            current = null;
        super.onDestroy();
    }

    /* nothing to do while connected; keep the keys away from Rockbox */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) { return true; }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) { return true; }

    @Override
    public void onBackPressed() { }
}
