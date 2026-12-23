package org.rockbox;

import org.rockbox.Y2VolumeController.Snapshot;

/** Scripted mixer for host tests. Echoes carry no trustworthy state. */
final class Y2VolumeReplay implements Y2VolumeController.Port {
    private int index, max;
    private String route = "speaker";
    private boolean muted, reject, switching;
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

    public void publish(int value, boolean initial) {
        System.out.println((initial ? "initial " : "level ") + Y2Volume.fromTenths(value * 10));
    }

    public void save(Snapshot state) {
        saved = state;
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
                case "gain": System.out.println("gain " + left + " " + right); break;
                default: throw new IllegalArgumentException(args[i]);
            }
        }
    }

    public static void main(String[] args) {
        new Y2VolumeReplay().run(args);
    }
}
