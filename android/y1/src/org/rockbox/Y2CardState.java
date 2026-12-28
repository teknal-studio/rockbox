/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.rockbox;

/** Main thread state. Each actual transition invalidates older callbacks. */
final class Y2CardState {
    // Same order as enum y2_phase in y2_card.h.
    static final int SCANNING = 3, INDEXING = 4, FAILED = 6;
    long generation, attempt, reopen;
    boolean mounted, visible;
    int phase, tracks, step, maximum;

    boolean change(boolean available) {
        if (mounted == available)
            return false;
        generation++;
        mounted = available;
        visible = false;
        phase = 0;
        return true;
    }

    void hide() { visible = false; }

    void progress(long[] s) {
        if (!mounted || s[0] != generation || s[1] < attempt)
            return;
        int next = (int)s[2];
        if (next == SCANNING || next == INDEXING) {
            if (attempt != s[1] || reopen != s[6])
                visible = true;
        } else if (next != FAILED || phase != FAILED || attempt != s[1]) {
            visible = next == FAILED;
        }
        attempt = s[1];
        phase = next;
        tracks = (int)s[3];
        step = (int)s[4];
        maximum = (int)s[5];
        reopen = s[6];
    }
}
