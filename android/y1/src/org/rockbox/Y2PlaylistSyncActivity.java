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
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Innioasis Y2: the screen shown while the playlists sync from a new
 * rekordbox export (Y2PlaylistSync), in the style of the disk mode screen.
 * It counts the playlists written, swallows the buttons, and on a failure
 * says so for a moment before Rockbox comes back.
 */
public class Y2PlaylistSyncActivity extends Activity
{
    private static Y2PlaylistSyncActivity current;
    /* the latest state, for a screen that comes up after it changed */
    private static int done = 0, total = 0;
    private static boolean failed = false;
    /* hide() came first: a screen that comes up after it closes at once */
    private static boolean hidden = false;

    private TextView title, subtitle, count;

    static void show(Context ctx)
    {
        done = total = 0;
        failed = false;
        hidden = false;
        Intent i = new Intent(ctx, Y2PlaylistSyncActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ctx.startActivity(i);
    }

    static void progress(int d, int t)
    {
        done = d;
        total = t;
        if (current != null)
            current.update();
    }

    static void failed()
    {
        failed = true;
        if (current != null)
            current.update();
    }

    static void hide()
    {
        hidden = true;
        Y2PlaylistSyncActivity a = current;
        if (a != null)
            a.finish();
    }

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
        title = line(30, true);
        subtitle = line(20, false);
        count = line(18, false);
        count.setPadding(0, 32, 0, 0);
        box.addView(title);
        box.addView(subtitle);
        box.addView(count);
        setContentView(box);
        current = this;
        update();
        if (hidden)
            finish();
    }

    private TextView line(int sp, boolean bold)
    {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 8, 0, 8);
        return t;
    }

    private void update()
    {
        if (failed) {
            title.setText("PLAYLISTS NOT UPDATED");
            subtitle.setText("Keeping the ones you had.");
            count.setText("");
            return;
        }
        title.setText("SYNCING PLAYLISTS");
        subtitle.setText("rekordbox -> Y2");
        count.setText(total > 0 ? done + " of " + total : "");
    }

    @Override
    protected void onDestroy()
    {
        if (current == this)
            current = null;
        super.onDestroy();
    }

    /* nothing to do meanwhile; keep the keys away from Rockbox */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) { return true; }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) { return true; }

    @Override
    public void onBackPressed() { }
}
