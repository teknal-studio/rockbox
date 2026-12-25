package org.rockbox;

import android.bluetooth.BluetoothA2dp;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;

import org.rockbox.Y2VolumeController.Snapshot;

/** Android 19 adapter. Broadcasts are hints to resample the music stream. */
final class Y2VolumePort extends BroadcastReceiver implements Y2VolumeController.Port {
    private static final int MUSIC = AudioManager.STREAM_MUSIC;
    private final Context context;
    private final AudioManager audio;
    private final RockboxPCM pcm;
    private final SharedPreferences prefs;
    private final Y2VolumeController controller = new Y2VolumeController(this);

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
        context.registerReceiver(this, actions);
        controller.start(new Snapshot(prefs.getString("route", ""),
                prefs.getInt("index", -1), prefs.getInt("max", -1),
                prefs.getBoolean("mute", false), prefs.getInt("position", -1)));
        return controller;
    }

    void close() {
        controller.close();
        context.unregisterReceiver(this);
    }

    public void onReceive(Context context, Intent intent) {
        controller.observed();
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
