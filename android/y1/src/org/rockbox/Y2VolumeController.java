package org.rockbox;

/** Serialize player commands and live mixer observations, including readback. */
final class Y2VolumeController {
    static final class Snapshot {
        final String route;
        final int index, max, position;
        final boolean muted;

        Snapshot(String route, int index, int max, boolean muted, int position) {
            this.route = route;
            this.index = index;
            this.max = max;
            this.muted = muted;
            this.position = position;
        }

        boolean matches(Snapshot other) {
            return other != null && route.equals(other.route) && index == other.index
                    && max == other.max && muted == other.muted;
        }

        int allowed() {
            return muted ? 0 : Y2Volume.floorPosition(index, max);
        }
    }

    interface Port {
        Snapshot read();
        void write(int index);
        void stereo(float left, float right);
        int jackState(); // 1 inserted, 0 removed, -1 unavailable
        void scheduleRouteCheck(Runnable check);
        int requestWiredPause();
        void publish(int value, boolean initial);
        void save(Snapshot snapshot);
    }

    private final Port port;
    // Also the expected echo, scoped to the current route. Never trust a
    // broadcast payload: several writes may have completed since it was sent.
    private Snapshot confirmed;
    private Snapshot beforeMute;
    private int a2dpCeiling = -1;
    private float left = 1, right = 1;
    private boolean silent, closed, returningVolume;
    private boolean wired, removedBefore;
    private Runnable pendingWarning;
    private volatile int wiredPauseId;

    Y2VolumeController(Port port) {
        this.port = port;
    }

    synchronized void start(Snapshot saved) {
        Snapshot now = port.read();
        int n = now.allowed();
        if (saved != null && !saved.muted && saved.max > 0 &&
                saved.position >= 0 && saved.position <= saved.allowed()) {
            if (now.matches(saved))
                n = saved.position;
            else if (now.muted && now.route.equals(saved.route) && now.max == saved.max)
                beforeMute = saved; // Validate the index once Android unmutes.
        }
        confirm(now, n);
    }

    private void confirm(Snapshot now, int n) {
        Snapshot old = confirmed;
        confirmed = new Snapshot(now.route, now.index, now.max, now.muted, n);
        // Unmute may precede the Bluetooth music index. At index zero
        // stay silent and wait for a live level or an explicit adjustment.
        if (!now.muted && (now.index > 0 || !"a2dp".equals(now.route)))
            a2dpCeiling = -1;
        apply();
        // A temporary system mute can mask the backing index as zero.
        // Keep the last audible context across a restart while muted.
        port.save(now.muted && beforeMute != null ? beforeMute : confirmed);
        if (!returningVolume && (old == null || old.position != n))
            port.publish(Y2Volume.nativeValue(n), old == null);
    }

    synchronized void observed() {
        observe(false);
    }

    synchronized void routeChanged() {
        observe(true);
    }

    private void observe(boolean routeEvent) {
        if (closed || confirmed == null) return;
        Snapshot now = port.read();
        if (!now.matches(confirmed))
            reconcile(now, routeEvent);
    }

    // Consume the wired edge even on a warning-only pull. A new insertion
    // must rearm the jack even if the mixer never reported speaker.
    synchronized void headset(int state, boolean initial) {
        if (closed || (state != 0 && state != 1)) return;
        if (initial || confirmed == null || state == 1)
            wired = state == 1;
        else if (wired)
            removeWired(false);
    }

    synchronized void becomingNoisy() {
        if (!closed && wired && confirmed != null && !"a2dp".equals(confirmed.route))
            removeWired(true);
    }

    private void removeWired(boolean warning) {
        port.stereo(0, 0);
        // Android doesn't identify the pull. After reinsertion even a
        // duplicate from the previous pull looks like a new warning. Mute
        // before checking the switch, which can lead the mixer route.
        if (warning && removedBefore) {
            int state = port.jackState();
            if (state == 1) {
                // Reconcile any speaker transition before restoring gain.
                observed();
                pendingWarning = null;
                apply();
                return;
            }
            if (state < 0) {
                // Keep silence through mixer updates until a jack/route
                // edge confirms removal or the route settles still wired.
                pendingWarning = new Runnable() {
                    public void run() { checkWarning(this); }
                };
                port.scheduleRouteCheck(pendingWarning);
                return;
            }
        }
        wired = false;
        removedBefore = true;
        pendingWarning = null;
        int id = port.requestWiredPause();
        if (id != 0) wiredPauseId = id;
        else apply(); // Inactive. Preserve any earlier mute until playback resumes.
    }

    private synchronized void checkWarning(Runnable check) {
        if (closed || pendingWarning != check) return;
        observed();
        if (pendingWarning != check) return; // Confirmed by the route change.
        if (port.jackState() == 0 || "speaker".equals(confirmed.route)) {
            removeWired(false);
        } else {
            pendingWarning = null;
            apply();
        }
    }

    int wiredPauseId() {
        return wiredPauseId;
    }

    synchronized void releaseWiredPause(int id) {
        if (closed || id == 0 || id != wiredPauseId) return;
        wiredPauseId = 0;
        apply();
    }

    private void reconcile(Snapshot now, boolean routeEvent) {
        // A volume notification can be the first evidence of the switch.
        if ("wired".equals(confirmed.route) && "speaker".equals(now.route))
            headset(0, false);
        int n = now.allowed();
        if (!confirmed.muted && now.muted)
            beforeMute = confirmed;
        boolean bluetooth = "a2dp".equals(now.route);
        boolean changed = !now.route.equals(confirmed.route);
        // A profile event can be the first read of the destination index,
        // even if an earlier notification already changed the route.
        if (changed || (routeEvent && bluetooth)) {
            // The mixer may mute before the route changes and stay muted
            // across a disconnect/reconnect. Remember only the level until
            // the first unmuted read, never a different device's index.
            if (changed && !confirmed.muted) a2dpCeiling = -1;
            if (a2dpCeiling < 0 && (bluetooth || "a2dp".equals(confirmed.route))) {
                Snapshot source = beforeMute != null ? beforeMute : confirmed;
                a2dpCeiling = source.position;
            }
            if (a2dpCeiling < 0)
                n = Math.min(n, confirmed.position);
            beforeMute = null;
        } else if (!now.muted && now.matches(beforeMute)) {
            // Android may report zero while muted. Restore the attenuation
            // only when the unmuted stream still matches its old context.
            n = beforeMute.position;
        }
        if (!now.muted) {
            if (a2dpCeiling >= 0) {
                n = Math.min(n, a2dpCeiling);
                if (limit >= 0) n = Math.min(n, limit);
            }
            beforeMute = null;
        }
        confirm(now, n);
    }

    // PCM starts before settings_load. Keep early presses in order until
    // settings_apply supplies the saved ceiling.
    private int limit = -1;
    private final java.util.ArrayDeque<Integer> pending = new java.util.ArrayDeque<Integer>();

    synchronized void setLimit(int position) {
        limit = position;
        while (!pending.isEmpty()) key(pending.remove());
    }

    private void adjust(int steps) {
        int current = confirmed.position;
        // Android can independently move above the player ceiling. Up then
        // does nothing, while Down still moves by the requested amount.
        if (steps > 0 && current >= limit) return;
        int next = Y2Volume.step(current, steps);
        select(steps > 0 ? Math.min(next, limit) : next);
    }

    synchronized void key(int delta) {
        if (closed) return;
        if (limit < 0) {
            pending.add(delta);
            return;
        }
        observed();
        adjust(delta);
    }

    // The UI thread consumes the result immediately. Posting another event
    // would put an obsolete absolute level behind already queued notches.
    // A zero delta reads the latest level when handling a queued notification.
    synchronized int wheel(int steps) {
        if (steps != 0 && !closed) {
            returningVolume = true;
            try {
                observed();
                adjust(steps);
            } finally {
                returningVolume = false;
            }
        }
        return Y2Volume.nativeValue(confirmed.position);
    }

    synchronized void nativeWrite(int tenths) {
        observed();
        if (closed || limit < 0) return;
        int previous = confirmed.position;
        select(Math.min(limit, Y2Volume.fromTenths(tenths)));
        // Native sound_set_volume has already stored the requested value.
        // Correct it if rounding or a denied write left the player unchanged.
        int actual = Y2Volume.nativeValue(confirmed.position);
        if (previous == confirmed.position && actual * 10 != tenths)
            port.publish(actual, false);
    }

    private void select(int requested) {
        if (confirmed.max <= 0 || confirmed.muted || requested == confirmed.position)
            return;
        int target = Y2Volume.index(requested, confirmed.max);
        if (target == confirmed.index) {
            confirm(confirmed, requested);
            return;
        }

        // Silence across the mixer transition in either direction. A denied
        // write or a route change must never inherit the requested gain.
        port.stereo(0, 0);
        port.write(target);
        Snapshot now = port.read();
        if (now.index == target && now.max == confirmed.max && !now.muted
                && now.route.equals(confirmed.route))
            confirm(now, requested);
        else if (now.matches(confirmed))
            apply();
        else
            reconcile(now, false);
    }

    synchronized void balance(float left, float right) {
        this.left = left;
        this.right = right;
        apply();
    }

    synchronized void silence(boolean active) {
        silent = active;
        apply();
    }

    private void apply() {
        if (closed) return;
        float gain = silent || pendingWarning != null || wiredPauseId != 0 ? 0
                : Y2Volume.gain(confirmed.position, confirmed.max, confirmed.index);
        port.stereo(left * gain, right * gain);
    }

    synchronized void close() {
        closed = true;
    }
}
