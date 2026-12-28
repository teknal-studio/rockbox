/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.rockbox;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.text.NumberFormat;

/** Main-thread view, reattached when the Rockbox framebuffer is recreated. */
final class Y2DatabaseOverlay extends LinearLayout {
    private static Y2DatabaseOverlay current;
    private static Y2CardState latest;
    private static volatile boolean showing;

    private final TextView title, detail;
    private final ProgressBar activity;

    Y2DatabaseOverlay(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setBackgroundColor(Color.BLACK);
        title = line(28, Typeface.BOLD);
        activity = new ProgressBar(context);
        addView(activity);
        detail = line(20, Typeface.NORMAL);
        current = this;
        render(latest);
    }

    private TextView line(int size, int style) {
        TextView text = new TextView(getContext());
        text.setTextColor(Color.WHITE);
        text.setTextSize(size);
        text.setTypeface(Typeface.MONOSPACE, style);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, 12, 0, 12);
        addView(text);
        return text;
    }

    static boolean showing() { return showing; }

    static void render(Y2CardState state) {
        latest = state;
        showing = state != null && state.visible;
        if (current == null) return;
        current.setVisibility(showing ? View.VISIBLE : View.GONE);
        if (!showing) return;
        boolean failed = state.phase == Y2CardState.FAILED;
        boolean indexing = state.phase == Y2CardState.INDEXING;
        current.title.setText(failed ? "Database not updated" :
                              indexing ? "BUILDING DATABASE" : "SCANNING SD CARD");
        current.activity.setVisibility(failed ? View.GONE : View.VISIBLE);
        current.detail.setText(failed ? "" : indexing ?
                "Step " + state.step + " of " + state.maximum :
                NumberFormat.getIntegerInstance().format(state.tracks)
                + (state.tracks == 1 ? " track found" : " tracks found"));
    }

    @Override protected void onDetachedFromWindow() {
        if (current == this) current = null;
        super.onDetachedFromWindow();
    }
}
