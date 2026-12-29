package org.rockbox;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;

import java.io.FileInputStream;
import java.io.IOException;

import org.rockbox.Y2VolumeController.Snapshot;

/** Android 19 adapter. Handle disconnects before resampling the music stream. */
final class Y2VolumePort extends BroadcastReceiver implements Y2VolumeController.Port {
    private static final int MUSIC = AudioManager.STREAM_MUSIC;
    // Normal broadcasts take effect immediately. Re-read once for a
    // delayed Bluetooth route or an ambiguous wired removal.
    private static final long ROUTE_RECHECK_MS = 1500;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Context context;
    private final AudioManager audio;
    private final RockboxPCM pcm;
    private final SharedPreferences prefs;
    private final Y2VolumeController controller = new Y2VolumeController(this);
    private final Runnable checkBluetooth = new Runnable() {
        public void run() { controller.routeChanged(); }
    };

    Y2VolumePort(Context context, AudioManager audio, RockboxPCM pcm) {
        this.context = context;
        this.audio = audio;
        this.pcm = pcm;
        prefs = context.getSharedPreferences("y2-volume", Context.MODE_PRIVATE);
    }

    Y2VolumeController start() {
        IntentFilter actions = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        actions.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
        actions.addAction(Intent.ACTION_HEADSET_PLUG);
        actions.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        actions.addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
        actions.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        controller.headset(audio.isWiredHeadsetOn() ? 1 : 0, true);
        context.registerReceiver(this, actions);
        controller.start(new Snapshot(prefs.getString("route", ""),
                prefs.getInt("index", -1), prefs.getInt("max", -1),
                prefs.getBoolean("mute", false), prefs.getInt("position", -1)));
        return controller;
    }

    void close() {
        controller.close();
        handler.removeCallbacksAndMessages(null);
        context.unregisterReceiver(this);
    }

    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                || BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED.equals(action)) {
            // The profile can notify us before AudioManager switches the
            // music stream. Never carry a pending check past disconnect.
            handler.removeCallbacks(checkBluetooth);
            controller.routeChanged();
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            if (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothA2dp.STATE_PLAYING)
                handler.postDelayed(checkBluetooth, ROUTE_RECHECK_MS);
            return;
        }
        if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action))
            controller.becomingNoisy();
        else if (Intent.ACTION_HEADSET_PLUG.equals(action))
            controller.headset(intent.getIntExtra("state", -1), isInitialStickyBroadcast());
        controller.observed();
    }

    public int requestWiredPause() {
        return pcm.requestWiredPause();
    }

    public int jackState() {
        // The legacy h2w switch distinguishes a real pull from a late
        // warning while AudioManager may still report the wired route.
        try (FileInputStream state = new FileInputStream("/sys/class/switch/h2w/state")) {
            switch (state.read()) {
                case '0': return 0;
                case '1': // Headset with mic
                case '2': return 1;
            }
        } catch (IOException | SecurityException unavailable) {
            // Some firmware exposes only Android's route and jack broadcasts.
        }
        return -1;
    }

    public void scheduleRouteCheck(Runnable check) {
        handler.postDelayed(check, ROUTE_RECHECK_MS);
    }

    private boolean muted() {
        // Hidden on API 19. Index zero alone must still allow the next Up.
        try {
            return (Boolean) AudioManager.class.getMethod("isStreamMute", int.class)
                    .invoke(audio, MUSIC);
        } catch (Exception unavailable) {
            return false;
        }
    }

    public Snapshot read() {
        String route = audio.isBluetoothA2dpOn() ? "a2dp"
                : audio.isWiredHeadsetOn() ? "wired" : "speaker";
        return new Snapshot(route, audio.getStreamVolume(MUSIC),
                audio.getStreamMaxVolume(MUSIC), muted(), -1);
    }

    public void write(int index) {
        try {
            audio.setStreamVolume(MUSIC, index, 0);
        } catch (SecurityException denied) {
            // Controller will reconcile the readback without retrying.
        }
    }

    public void stereo(float left, float right) {
        pcm.setStereoVolume(left, right);
    }

    public void publish(int value, boolean initial) {
        pcm.publishVolume(initial ? value - 1000 : value);
    }

    public void save(Snapshot state) {
        // A2DP presence alone cannot identify the same Bluetooth device.
        prefs.edit().putString("route", "a2dp".equals(state.route) ? "" : state.route)
                .putInt("index", state.index).putInt("max", state.max)
                .putBoolean("mute", state.muted).putInt("position", state.position).apply();
    }
}
