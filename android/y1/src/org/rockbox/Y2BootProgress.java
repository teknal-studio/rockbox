package org.rockbox;

/**
 * One startup per Y2 process. The service may start before HOME, and HOME
 * may be recreated without another start. Only the current listener belongs
 * to an activity. All state here is independent of Android and of time.
 */
final class Y2BootProgress {
    static final Y2BootProgress SHARED = new Y2BootProgress();

    /* Constant width keeps the centered task still while the dots cycle. */
    static String dots(int tick) {
        return tick % 3 == 0 ? ".  " : tick % 3 == 1 ? ".. " : "...";
    }

    /* Native startup events in android/system-target.h. */
    static final int Y2_BOOT_INPUT = 1;
    private static final int Y2_BOOT_SETTINGS = 2,
            Y2_BOOT_DATABASE = 3, Y2_BOOT_STEP = 4, Y2_BOOT_PLAYLISTS = 5,
            Y2_BOOT_AUDIO = 6, Y2_BOOT_THEME = 7, Y2_BOOT_DONE = 8,
            Y2_BOOT_OPEN = 9, Y2_BOOT_PRESENT = 10;

    enum Stage {
        START("Starting player", ""),
        WAIT("Waiting for storage", "Storage ready"),
        CHECK("Checking player files", "Checked player files"),
        LOAD("Loading player", "Loaded player"),
        UNPACK("Unpacking player files", "Unpacked player files"),
        DEFAULTS("Setting up defaults", "Saved defaults"),
        SETTINGS("Loading settings", "Loaded settings"),
        DATABASE("Checking music database", "Checked music database"),
        PLAYLISTS("Preparing playlists", "Prepared playlists"),
        AUDIO("Starting audio", "Started audio"),
        THEME("Loading theme", "Loaded theme"),
        OPEN("Opening player", "");

        final String active, finished;
        Stage(String active, String finished) {
            this.active = active;
            this.finished = finished;
        }
    }

    static final class Snapshot {
        final String older, newer, task, count, warning;
        final boolean visible, inputReady;

        Snapshot(Y2BootProgress boot) {
            older = boot.older;
            newer = boot.newer;
            task = boot.stage.active;
            count = boot.counter();
            warning = boot.warning;
            visible = boot.visible;
            inputReady = boot.inputReady;
        }
    }

    private Stage stage = Stage.START;
    private String older = "", newer = "", warning = "";
    private int value, total;
    private boolean visible = true;
    private volatile boolean inputReady;
    private boolean presenting;
    private long surface;
    private Runnable listener;

    synchronized Snapshot snapshot() {
        return new Snapshot(this);
    }

    boolean inputReady() {
        return inputReady;
    }

    /* The listener only schedules a read on the main looper. */
    synchronized void subscribe(Runnable notify) {
        listener = notify;
    }

    synchronized void unsubscribe(Runnable notify) {
        if (listener == notify) listener = null;
    }

    private void changed() {
        if (listener != null) listener.run();
    }

    synchronized void begin(Stage next) {
        if (!visible || stage == next) return;
        stage = next;
        value = total = 0;
        changed();
    }

    synchronized void complete() {
        if (!visible || stage.finished.length() == 0) return;
        older = newer;
        newer = stage.finished;
        begin(Stage.START);
    }

    synchronized void fail() {
        if (!visible) return;
        if (stage == Stage.UNPACK) warning = "Could not unpack player files.";
        else if (stage == Stage.DEFAULTS) warning = "Could not save defaults.";
        begin(Stage.START);
    }

    synchronized void count(int n, int max) {
        if (!visible || (stage != Stage.UNPACK && stage != Stage.DATABASE)) return;
        if (max <= 0 || n < 0 || n > max || (stage == Stage.DATABASE && n == 0))
            n = max = 0;
        if (value == n && total == max) return;
        value = n;
        total = max;
        changed();
    }

    private String counter() {
        if (total == 0) return "";
        return (stage == Stage.DATABASE ? "Step " : "") + value + " of " + total;
    }

    synchronized void nativeEvent(int event, int n, int max) {
        if (!visible) return;
        switch (event) {
        case Y2_BOOT_INPUT:
            inputReady = true;
            changed();
            break;
        case Y2_BOOT_SETTINGS: begin(Stage.SETTINGS); break;
        case Y2_BOOT_DATABASE: begin(Stage.DATABASE); break;
        case Y2_BOOT_STEP: count(n, max); break;
        case Y2_BOOT_PLAYLISTS: begin(Stage.PLAYLISTS); break;
        case Y2_BOOT_AUDIO: begin(Stage.AUDIO); break;
        case Y2_BOOT_THEME: begin(Stage.THEME); break;
        case Y2_BOOT_DONE: complete(); break;
        case Y2_BOOT_OPEN: begin(Stage.OPEN); break;
        case Y2_BOOT_PRESENT:
            presenting = inputReady && stage == Stage.OPEN;
            break;
        }
    }

    synchronized void unavailable() {
        if (!visible) return;
        inputReady = true;
        cancel();
    }

    /* Only a post that started after PRESENT on the current surface counts.
     * A delayed attachment can still present the already composed screen. */
    synchronized long attachSurface() {
        return ++surface;
    }

    synchronized void detachSurface(long generation) {
        if (generation == surface) ++surface;
    }

    synchronized long frameToken(long generation) {
        return visible && presenting && generation == surface ? generation : 0;
    }

    synchronized boolean framePosted(long token) {
        if (!visible || !presenting || token == 0 || token != surface) return false;
        cancel();
        return true;
    }

    synchronized void promptDrawn() {
        if (inputReady && stage == Stage.OPEN) cancel();
    }

    synchronized void cancel() {
        if (!visible) return;
        visible = false;
        changed();
    }
}
