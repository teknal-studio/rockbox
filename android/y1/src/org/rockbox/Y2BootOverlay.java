package org.rockbox;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import java.util.concurrent.atomic.AtomicBoolean;

/** HOME's first frame. The framebuffer and hold controls live underneath. */
final class Y2BootOverlay extends View {
    private static final int DOT_MS = 400;
    private final RockboxActivity home;
    private final Y2BootProgress boot = Y2BootProgress.SHARED;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Y2BootProgress.Snapshot state;
    private int tick;

    Y2BootOverlay(RockboxActivity activity) {
        super(activity);
        home = activity;
        state = boot.snapshot();
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.MONOSPACE);
        setBackgroundColor(Color.BLACK);
        if (!state.visible) setVisibility(GONE);
    }

    /* The worker can finish many archive entries in one display frame.
     * Keep just one outstanding refresh, with history in the model. */
    private final Runnable changed = new Runnable() {
        public void run() {
            if (queued.compareAndSet(false, true)) main.post(refresh);
        }
    };

    private final Runnable refresh = new Runnable() {
        public void run() {
            queued.set(false);
            state = boot.snapshot();
            if (state.inputReady) home.attachPlayer();
            if (state.visible) {
                invalidate();
            } else {
                pause();
                setVisibility(GONE);
            }
        }
    };

    private final Runnable pulse = new Runnable() {
        public void run() {
            tick = (tick + 1) % 3;
            invalidate();
            main.postDelayed(this, DOT_MS);
        }
    };

    void resume() {
        boot.subscribe(changed);
        refresh.run();
        if (state.visible) main.postDelayed(pulse, DOT_MS);
    }

    void pause() {
        boot.unsubscribe(changed);
        main.removeCallbacks(refresh);
        main.removeCallbacks(pulse);
        queued.set(false);
    }

    private void line(Canvas canvas, String value, int baseline, int size, boolean bold, int color) {
        text.setColor(color);
        text.setFakeBoldText(bold);
        text.setTextSize(size);
        canvas.drawText(value, 240, baseline, text);
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.scale(getWidth() / 480f, getHeight() / 360f);
        line(canvas, "STARTING UP", 72, 30, true, Color.WHITE);
        line(canvas, state.older, 130, 19, false, Color.LTGRAY);
        line(canvas, state.newer, 160, 19, false, Color.LTGRAY);
        line(canvas, "> " + state.task + " " + Y2BootProgress.dots(tick), 202, 22, true, Color.WHITE);
        line(canvas, state.count, 240, 19, false, Color.WHITE);
        line(canvas, state.warning, 302, 18, false, Color.WHITE);
        canvas.restore();
    }
}
