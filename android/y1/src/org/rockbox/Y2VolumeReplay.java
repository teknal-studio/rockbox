package org.rockbox;

import java.util.ArrayDeque;
import org.rockbox.Y2VolumeController.Snapshot;

/** Scripted mixer for host tests. Echoes carry no trustworthy state. */
final class Y2VolumeReplay implements Y2VolumeController.Port {
    // Wheel commands and delayed volume notifications share one FIFO.
    private final ArrayDeque<String> queue = new ArrayDeque<String>();
    private final ArrayDeque<Runnable> checks = new ArrayDeque<Runnable>();
    private int bar, limit = 20;
    private int index, max;
    private String route = "speaker";
    private boolean muted, reject, switching;
    private boolean inactive;
    private int physical, pauseId, protectedId;
    private float left, right;
    private Snapshot saved;
    private Y2VolumeController controller;

    public Snapshot read() {
        return new Snapshot(route, index, max, muted, -1);
    }

    public void write(int target) {
        System.out.println("write " + target);
        if (left != 0 || right != 0) throw new AssertionError("unsilenced write");
        if (switching) {
            route = "wired";
            index = 16;
        } else if (!reject) index = target;
    }

    public void stereo(float l, float r) {
        left = l;
        right = r;
    }

    public int jackState() {
        if (left != 0 || right != 0) throw new AssertionError("jack read before silence");
        return physical;
    }

    public void scheduleRouteCheck(Runnable check) {
        checks.add(check);
    }

    public int requestWiredPause() {
        if (left != 0 || right != 0) throw new AssertionError("pause before silence");
        if (inactive) return 0;
        if (protectedId != 0) return protectedId;
        protectedId = ++pauseId;
        System.out.println("pause " + protectedId);
        return protectedId;
    }

    public void publish(int value, boolean initial) {
        queue.add("level:" + value);
        System.out.println((initial ? "initial " : "level ") + Y2Volume.fromTenths(value * 10));
    }

    public void save(Snapshot state) {
        saved = state;
    }

    private void tick() {
        String[] item = queue.remove().split(":");
        int value = Integer.parseInt(item[1]);
        if ("wheel".equals(item[0])) {
            bar = controller.wheel(value);
        } else if (value == controller.wheel(0)) {
            bar = value;
        }
    }

    private void run(String[] args) {
        String[] start = args[0].split(":");
        max = Integer.parseInt(start[0]);
        index = Integer.parseInt(start[1]);
        for (int i = 0; i < args.length; i++) {
            String[] event = (i == 0 ? "restart" : args[i]).split(":");
            int value = event.length > 1 ? Integer.parseInt(event[1]) : 0;
            switch (event[0]) {
                case "restart":
                    controller = new Y2VolumeController(this);
                    controller.start(saved);
                    if (i != 0 || start.length == 2) controller.setLimit(limit);
                    break;
                case "wheel": queue.add(args[i]); break;
                case "limit": limit = value; controller.setLimit(limit); break;
                case "tick": tick(); break;
                case "drain":
                    while (!queue.isEmpty()) tick();
                    System.out.println("bar " + Y2Volume.fromTenths(bar * 10)
                            + " audio " + Y2Volume.fromTenths(controller.wheel(0) * 10));
                    break;
                case "native": controller.nativeWrite(value); break;
                case "balance": controller.balance(.25f, 1); break;
                case "stop": controller.silence(true); break;
                case "resume": controller.silence(false); break;
                case "release": break;
                case "repeat":
                case "+": controller.key(1); break;
                case "-": controller.key(-1); break;
                case "echo": controller.observed(); break;
                case "reject": reject = true; break;
                case "switch": switching = true; break;
                case "mute": muted = true; controller.observed(); break;
                case "unmute": muted = false; controller.observed(); break;
                case "max": max = value; controller.observed(); break;
                case "external": index = value; controller.observed(); break;
                case "route": route = "wired"; index = value; controller.routeChanged(); break;
                case "jack":
                case "sticky":
                    if (value == 0 || value == 1) {
                        physical = value;
                        route = value == 1 ? "wired" : "speaker";
                    }
                    controller.headset(value, "sticky".equals(event[0]));
                    controller.observed();
                    break;
                case "physical": physical = value; break;
                case "recheck": checks.remove().run(); break;
                case "noisy": controller.becomingNoisy(); controller.observed(); break;
                case "bluetooth": route = "a2dp"; controller.observed(); break;
                case "a2dp":
                case "speaker":
                    route = event[0];
                    index = value;
                    if (event.length > 2) muted = Integer.parseInt(event[2]) != 0;
                    controller.routeChanged();
                    break;
                case "inactive": inactive = true; break;
                case "pressed": protectedId = 0; break;
                case "play":
                    if (value == protectedId) protectedId = 0;
                    controller.releaseWiredPause(value);
                    break;
                case "gain": System.out.println("gain " + left + " " + right); break;
                default: throw new IllegalArgumentException(args[i]);
            }
        }
    }

    public static void main(String[] args) {
        new Y2VolumeReplay().run(args);
    }
}
