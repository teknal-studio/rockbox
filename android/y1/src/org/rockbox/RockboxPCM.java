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

import java.util.Arrays;
import org.rockbox.Helper.Logger;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

public class RockboxPCM extends AudioTrack 
{
    private static final int streamtype = AudioManager.STREAM_MUSIC;
    private static final int samplerate = 44100;
    /* should be CHANNEL_OUT_STEREO in 2.0 and above */
    private static final int channels = 
            AudioFormat.CHANNEL_OUT_STEREO;
    private static final int encoding = 
            AudioFormat.ENCODING_PCM_16BIT;
    private AudioManager audiomanager;
    private RockboxService rbservice;
    private byte[] raw_data;
    private volatile boolean primeOutput;

    private int refillmark;
    private int maxstreamvolume;
    private int setstreamvolume = -1;
    private float minpcmvolume;
    private float curpcmvolume = 0;
    private float curleftvol = 0;
    private float currightvol = 0;
    private float pcmrange;

    /* 8k is plenty, but some devices may have a higher minimum.
     * 8k represents 125ms of audio */
    private static final int chunkSize =
        Math.max(8<<10, getMinBufferSize(samplerate, channels, encoding));
    Streamer streamer;

    private static final java.util.ArrayList<Integer> pendingKeys =
            new java.util.ArrayList<Integer>();
    private static Y2VolumeController active;
    private Y2VolumePort volumePort;
    private Y2VolumeController volume;

    static synchronized boolean volumeKey(int delta) {
        if (active == null) pendingKeys.add(delta);
        else active.key(delta);
        return true;
    }

    static synchronized void refreshVolume() {
        if (active != null) active.observed();
    }

    void publishVolume(int value) {
        postVolumeChangedEvent(value);
    }

    public RockboxPCM()
    {
        super(streamtype, samplerate,  channels, encoding,
                chunkSize, AudioTrack.MODE_STREAM);

        streamer = new Streamer(chunkSize);
        raw_data = new byte[chunkSize]; /* in shorts */
        Arrays.fill(raw_data, (byte) 0);

        /* find cleaner way to get context? */
        rbservice = RockboxService.getInstance();
        audiomanager =
            (AudioManager) rbservice.getSystemService(Context.AUDIO_SERVICE);
        maxstreamvolume = audiomanager.getStreamMaxVolume(streamtype);

        minpcmvolume = getMinVolume();
        pcmrange = getMaxVolume() - minpcmvolume;

        if (RockboxFramebuffer.IS_Y2) {
            synchronized (RockboxPCM.class) {
                volumePort = new Y2VolumePort(rbservice, audiomanager, this);
                volume = volumePort.start();
                active = volume;
                registerOutput();
                for (int delta : pendingKeys) volume.key(delta);
                pendingKeys.clear();
            }
        } else {
            setupVolumeHandler();
            postVolume(audiomanager.getStreamVolume(streamtype));
        }
        streamer.start();
    }

    /**
     * This class does the actual playback work. Its run() method
     * continuously writes data to the AudioTrack. This operation blocks
     * and should therefore be run on its own thread.
     */
    private class Streamer extends Thread
    {
        byte[] buffer;
        private volatile boolean quit = false;

        Streamer(int bufsize)
        {
            super("audio thread");
            buffer = new byte[bufsize];
        }

        @Override
        public void run()
        {
            /* THREAD_PRIORITY_URGENT_AUDIO can only be specified via
             * setThreadPriority(), and not via thread.setPriority(). This is
             * also how the android's HandlerThread class implements it */
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            while (!quit && !cardLost)
            {
                switch(getPlayState())
                {
                    case PLAYSTATE_PLAYING:
                        // AudioTrack may keep running through a mixer pause.
                        // The mixer handles a new non-track source inside nativeWrite.
                        if (volume != null) {
                            int id = volume.wiredPauseId();
                            if (id != 0 && wiredPlaybackResumed())
                                volume.releaseWiredPause(id);
                        }
                        if (primeOutput) {
                            primeOutput = false;
                            writeAudio(raw_data, 0, raw_data.length);
                        }
                        if (!cardLost) nativeWrite(buffer, buffer.length);
                        break;
                    case PLAYSTATE_PAUSED:
                    case PLAYSTATE_STOPPED:
                    {
                        synchronized (this)
                        {
                            if (quit || cardLost) return;
                            try
                            {
                                wait();
                            }
                            catch (InterruptedException e) { e.printStackTrace(); }
                            break;
                        }
                    }
                }
            }
        }

        synchronized void quit()
        {
            quit = true;
            notify();
        }

        synchronized void kick()
        {
            notify();
        }

        void quitAndJoin()
        {
            while(true)
            {
                try
                {
                    quit();
                    join();
                    return;
                }
                catch (InterruptedException e) { }
            }
        }
    }

    private native void postVolumeChangedEvent(int volume);
    native int requestWiredPause();
    private native boolean wiredPlaybackResumed();

    private static volatile boolean cardLost;
    private static volatile RockboxPCM output;

    // The next card starts in a new process. Publish first so loss racing
    // construction is seen either here or by the receiver.
    private void registerOutput() {
        output = this;
        if (cardLost) discardCardAudio();
    }

    static void onCardLost() {
        cardLost = true;
        RockboxPCM pcm = output;
        if (pcm != null) pcm.discardCardAudio();
    }

    private void discardCardAudio() {
        synchronized (volume.outputLock) {
            if (output != this) return;
            volume.retireCard();
            try {
                super.pause();
                super.flush();
            } catch (IllegalStateException unavailable) {
                // Keep the mute even if the track cannot be flushed.
            }
        }
    }

    // Called without the native PCM lock. A blocking write may have
    // accepted more frames after the receiver's first flush.
    private int writeAudio(byte[] data, int offset, int size) {
        if (cardLost) return -1;
        int result = write(data, offset, size);
        if (cardLost) {
            discardCardAudio();
            return -1;
        }
        return result;
    }

    // Called on the streamer between writes, after the mixer has discarded
    // its old frames. Flush AudioTrack while still muted. Use the base class
    // directly so this cannot trigger a Rockbox play command or route refresh.
    private void startNonTrack(int id) {
        synchronized (volume) {
            synchronized (volume.outputLock) {
                if (cardLost || id == 0 || id != volume.wiredPauseId()) return;
                super.pause();
                super.flush();
                super.play();
            }
            volume.releaseWiredPause(id);
        }
    }

    private void postVolume(int volume)
    {
        int rbvolume = ((maxstreamvolume - volume) * -99) /
            maxstreamvolume;
        Logger.d("java:postVolumeChangedEvent, avol "+volume+" rbvol "+rbvolume);
        postVolumeChangedEvent(rbvolume);
    }
    
    private void setupVolumeHandler()
    {
        BroadcastReceiver broadcastReceiver = new BroadcastReceiver()
        {
            @Override
            public void onReceive(Context context, Intent intent)
            {
                int streamType = intent.getIntExtra(
                    "android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                int volume = intent.getIntExtra(
                    "android.media.EXTRA_VOLUME_STREAM_VALUE", -1);

                if (streamType == RockboxPCM.streamtype &&
                    volume != -1 &&
                    volume != setstreamvolume &&
                    rbservice.isRockboxRunning())
                {
                    postVolume(volume);
                }
            }
        };

        /* at startup, change the internal rockbox volume to what the global
           android music stream volume is */
        int volume = audiomanager.getStreamVolume(streamtype);
        int rbvolume = ((maxstreamvolume - volume) * -99) / maxstreamvolume;
        postVolumeChangedEvent(rbvolume);

        /* We're relying on internal API's here,
           this can break in the future! */
        rbservice.registerReceiver(
            broadcastReceiver,
            new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
    }

    private int bytes2frames(int bytes) 
    {
        /* 1 sample is 2 bytes, 2 samples are 1 frame */
        return (bytes/4);
    }

    private int frames2bytes(int frames) 
    {
        /* 1 frame is 2 samples, 1 sample is 2 bytes */
        return (frames*4);
    }

    private void play_pause(boolean pause) 
    {
        if (cardLost) return;
        RockboxService service = RockboxService.getInstance();
        if (pause)
        {
            Intent widgetUpdate = new Intent("org.rockbox.UpdateState");
            widgetUpdate.putExtra("state", "pause");
            service.sendBroadcast(widgetUpdate);
            service.stopForeground();
            pause();
        }
        else
        {
            Intent widgetUpdate = new Intent("org.rockbox.UpdateState");
            widgetUpdate.putExtra("state", "play");
            service.sendBroadcast(widgetUpdate);
            service.startForeground();
            if (getPlayState() == AudioTrack.PLAYSTATE_STOPPED)
            {
                // Prime with silence. On Y2 only the streamer may block on
                // a write since this callback runs under the PCM lock.
                if (volume != null) primeOutput = true;
                else write(raw_data, 0, raw_data.length);
            }
            play();
        }
    }

    @Override
    public void play() throws IllegalStateException
    {
        if (volume != null) {
            volume.observed();
            synchronized (volume.outputLock) {
                if (cardLost) return;
                super.play();
            }
        } else super.play();
        /* when stopped or paused the streamer is in a wait() state. need
         * it to wake it up */
        streamer.kick();
    }

    @Override
    public synchronized void stop() throws IllegalStateException 
    {
        /* flush pending data, but turn the volume off so it cannot be heard.
         * This is so that we don't hear old data if music is resumed very
         * quickly after (e.g. when seeking).
         */
        float old_vol = curpcmvolume; 
        try {
            if (volume != null) volume.silence(true);
            else setStereoVolume(0, 0);
            flush();
            super.stop();
        } catch (IllegalStateException e) {
            throw new IllegalStateException(e);
        } finally {
            if (volume != null) volume.silence(false);
            else setStereoVolume(old_vol, old_vol);
        }

        Intent widgetUpdate = new Intent("org.rockbox.UpdateState");
        widgetUpdate.putExtra("state", "stop");
        RockboxService.getInstance().sendBroadcast(widgetUpdate);
        RockboxService.getInstance().stopForeground();
    }

    @Override
    public void release()
    {
        if (volumePort != null) {
            synchronized (RockboxPCM.class) {
                if (active == volume) active = null;
                synchronized (volume.outputLock) {
                    if (output == this) output = null;
                }
                volumePort.close();
                volumePort = null;
            }
        }
        super.release();
        /* stop streamer if this AudioTrack is destroyed by whomever */
        streamer.quitAndJoin();
    }

    public int setStereoVolume(float leftVolume, float rightVolume)
    {
        curpcmvolume = leftVolume;
        return super.setStereoVolume(leftVolume, rightVolume);
    }

    private void setVolumeLimit(int position)
    {
        if (volume != null) volume.setLimit(position);
    }

    private int wheelVolume(int steps)
    {
        return volume == null ? 1 : volume.wheel(steps);
    }

    private void set_volume(int volume)
    {
        if (this.volume != null) {
            this.volume.nativeWrite(volume);
            return;
        }
        Logger.d("java:set_volume("+volume+")");
        /* Rockbox 'volume' is 0..-990 deci-dB attenuation.
           Android streams have rather low resolution volume control,
           typically 8 or 15 steps.
           Therefore we use the pcm volume to add finer steps between
           every android stream volume step.
           It's not "real" dB, but it gives us 100 volume steps.
        */

        float fraction = 1 - (volume / -990.0f);
        int streamvolume = (int)Math.ceil(maxstreamvolume * fraction);
        int oldstreamvolume = audiomanager.getStreamVolume(streamtype);
        if (streamvolume != oldstreamvolume) {
            Logger.d("java:setStreamVolume("+streamvolume+")");
            setstreamvolume = streamvolume;
            audiomanager.setStreamVolume(streamtype, streamvolume, 0);
        }

        if (streamvolume > 0) {
            setStereoVolume(curleftvol, currightvol);
        }
    }

    private void set_balance(int balance_i){
        float mLeftVol = 1.0f;
        float mRightVol = 1.0f;
        float balance = (float) balance_i / 100.0f;

        // left
        if (balance < 0) {
            mLeftVol = 1.0f;
            mRightVol = (1.0f + balance);
        // right
        } else {
            mLeftVol = (1.0f - balance);
            mRightVol = 1.0f;
        }
        if (volume != null) {
            volume.balance(mLeftVol, mRightVol);
            return;
        }
        setStereoVolume(mLeftVol, mRightVol);
        curleftvol = mLeftVol;
        currightvol = mRightVol;
    }

    public native int nativeWrite(byte[] temp, int len);
}
