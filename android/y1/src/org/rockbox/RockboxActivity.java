/***************************************************************************
 *             __________               __   ___.
 *   Open      \______   \ ____   ____ |  | _\_ |__   _______  ___
 *   Source     |       _//  _ \_/ ___\|  |/ /| __ \ /  _ \  \/  /
 *   Jukebox    |    |   (  <_> )  \___|    < | \_\ (  <_> > <  <
 *   Firmware   |____|_  /\____/ \___  >__|_ \|___  /\____/__/\_ \
 *                     \/            \/     \/    \/            \/
 * $Id$
 *
 * Copyright (C) 2010 Thomas Martitz
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * This software is distributed on an "AS IS" basis, WITHOUT WARRANTY OF ANY
 * KIND, either express or implied.
 *
 ****************************************************************************/

package org.rockbox;

import org.rockbox.Helper.MediaButtonReceiver;
import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.ResultReceiver;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.content.Context;
import android.os.PowerManager;
import android.util.Log;
import android.app.ActivityManager;
import java.util.List;

public class RockboxActivity extends Activity 
{
    private FrameLayout player;
    private RockboxFramebuffer framebuffer;
    private Y2BootOverlay startup;
    private boolean resumed;

    /** Called when the activity is first created. */
    @Override
    public void onCreate(Bundle savedInstanceState) 
    {
        if (!RockboxFramebuffer.IS_Y2)
            System.loadLibrary("rockbox");
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                             WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (RockboxFramebuffer.IS_Y2) {
            player = new FrameLayout(this);
            startup = new Y2BootOverlay(this);
            player.addView(startup);
            setContentView(player);
        }
        Intent intent = new Intent(this, RockboxService.class);
        intent.setAction(Intent.ACTION_MAIN);
        intent.putExtra("callback", new ResultReceiver(new Handler(getMainLooper())) {
            private boolean unzip = false;
            private ProgressDialog loadingdialog;
            private void createProgressDialog()
            {
                loadingdialog = new ProgressDialog(RockboxActivity.this);
                loadingdialog.setMessage(getString(R.string.rockbox_extracting));
                loadingdialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
                loadingdialog.setIndeterminate(true);
                loadingdialog.setCancelable(false);
                loadingdialog.show();
            }

            @Override
            protected void onReceiveResult(final int resultCode, final Bundle resultData)
            {
                if (startup != null) {
                    /* The Y2 keeps one root, even across a postponed start.
                     * Service events alone never make a frame usable. */
                    if (resultCode == RockboxService.RESULT_SERVICE_RUNNING && resumed)
                        setServiceActivity(true);
                    if (resultCode == RockboxService.RESULT_ROCKBOX_EXIT)
                        finish();
                    return;
                }
                RockboxFramebuffer fb;
                switch (resultCode) {
                    case RockboxService.RESULT_INVOKING_MAIN:
                        if (loadingdialog != null)
                            loadingdialog.dismiss();
                        fb = new RockboxFramebuffer(RockboxActivity.this);
                        setContentView(Y2HoldOverlay.wrap(RockboxActivity.this, fb));
                        fb.requestFocus();
                        break;
                    case RockboxService.RESULT_LIB_LOAD_PROGRESS:
                        if (loadingdialog == null)
                            createProgressDialog();
                        loadingdialog.setIndeterminate(false);
                        loadingdialog.setMax(resultData.getInt("max", 100));
                        loadingdialog.setProgress(resultData.getInt("value", 0));
                        break;
                    case RockboxService.RESULT_LIB_LOADED:
                        unzip = resultData.getBoolean("unzip");
                        break;
                    case RockboxService.RESULT_SERVICE_RUNNING:
                        if (!unzip) /* defer to RESULT_INVOKING_MAIN */
                        {
                            fb = new RockboxFramebuffer(RockboxActivity.this);
                            setContentView(Y2HoldOverlay.wrap(RockboxActivity.this, fb));
                            fb.requestFocus();
                        }
                        setServiceActivity(true);
                        break;
                    case RockboxService.RESULT_ERROR_OCCURED:
                        Toast.makeText(RockboxActivity.this, resultData.getString("error"), Toast.LENGTH_LONG);
                        break;
                    case RockboxService.RESULT_ROCKBOX_EXIT:
                        finish();
                        break;
                }
            }
        });
        startService(intent);
    }

    private void setServiceActivity(boolean set)
    {
        RockboxService s = RockboxService.getInstance();
        if (s != null && (set || s.getActivity() == this))
            s.setActivity(set ? this : null);
    }

    /* Called on the main looper after button_init, including late HOME
     * attachment to an already running service. */
    void attachPlayer()
    {
        if (!resumed || framebuffer != null || !RockboxService.nativeRunning
                || Y2RockboxHandover.handingOver())
            return;
        framebuffer = new RockboxFramebuffer(this);
        player.addView(Y2HoldOverlay.wrap(this, framebuffer), 0);
        framebuffer.requestFocus();
        keyLock(false);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event)
    {
        if (startup != null && framebuffer == null) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN)
                    RockboxPCM.volumeKey(code == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    public void onResume()
    {
        super.onResume();
        resumed = true;
        if (startup != null) {
            setVisible(true);
            setServiceActivity(true);
            if (framebuffer != null && RockboxService.nativeRunning
                    && !Y2RockboxHandover.handingOver()) {
                RockboxPCM.refreshVolume();
                keyLock(false);
            }
            startup.resume();
            return;
        }
        RockboxFramebuffer fb = new RockboxFramebuffer(this);
        setContentView(Y2HoldOverlay.wrap(RockboxActivity.this, fb));
        fb.requestFocus();
        setVisible(true);
        setServiceActivity(true);
        /* disable key lock */
        keyLock(false);
    }
    
    /* this is also called when the backlight goes off,
     * which is nice 
     */
    @Override
    protected void onPause() 
    {
        super.onPause();
        resumed = false;
        if (startup != null) startup.pause();
        /* this will cause the framebuffer's Surface to be destroyed, enabling
         * us to disable drawing */
        setVisible(false);
        /* Key lock clears the button queue, including a pending USB/sync exit. */
        if (startup == null || (framebuffer != null && RockboxService.nativeRunning
                && !Y2RockboxHandover.handingOver()))
            keyLock(true);
    }
    
    @Override
    protected void onStop() 
    {
        super.onStop();
        setServiceActivity(false);
    }
    
    @Override
    protected void onDestroy() 
    {
        if (startup != null) startup.pause();
        super.onDestroy();
        setServiceActivity(false);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (startup != null && MediaButtonReceiver.prefs == null)
            return; /* HOME got focus before the service created the receiver */

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm.isScreenOn();
        if (hasFocus) {
            MediaButtonReceiver.setDpadMode(0);
            Log.d("RockboxActivity", "back in Rockbox, disable dpad mode");
        }
        /* also check if the screen is on since the activity also loose focus if screen is off while in Rockbox */
        else if (!hasFocus && screenOn) {
            String foregroundPackage = getForegroundPackageName(this);
            if (foregroundPackage.equals("com.mediatek.FMRadio")){
                MediaButtonReceiver.setDpadMode(1); // fm specific remapping
            } else {
                MediaButtonReceiver.setDpadMode(2); // other menus
            }
        }
    }

    private String getForegroundPackageName(Context context) {
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);

        try {
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty()) {
                return tasks.get(0).baseActivity.getPackageName();
            }
        } catch (Exception e) {
            Log.e("RockboxActivity", "Error getting foreground package", e);
        }

        return "unknown";
    }

    /* call native method to trigger key lock */
    public native static void keyLock(boolean keyLock);

}
