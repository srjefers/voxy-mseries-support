package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.HashSet;

public final class NearFirstRegression {
    public static void main(String[] args) {
        entry();
        var tracker = new RenderDistanceTracker(1, 0, 0, key -> {
            if (key != WorldEngine.getWorldSectionId(4, -1, 0, 0)) throw new AssertionError("initial center");
        }, key -> { throw new AssertionError("unexpected unload"); });
        if (!tracker.setCenterAndProcess(-0.5, 0)) throw new AssertionError("missing initial request");
        travel();
    }

    static void entry() {
        var order = new ArrayList<Long>();
        var tracker = new RenderDistanceTracker(40, 0, 0, order::add, p -> { throw new AssertionError("unexpected unload"); });
        tracker.setRenderDistance(42);
        int frames = 0;
        while (true) {
            int before = order.size();
            if (!tracker.setCenterAndProcess(256, -256)) break;
            if (++frames > 300 || order.size() - before > 40) throw new AssertionError("frame budget");
        }
        long home = WorldEngine.getWorldSectionId(4, 0, 0, -1);
        System.out.println("home region frame=" + (1 + order.indexOf(home)/40) + ", total frames=" + frames + ", regions=" + order.size());
        if (order.isEmpty() || order.getFirst() != home) throw new AssertionError("first region " + WorldEngine.pprintPos(order.getFirst()));
        if (order.size() != 5525 || new HashSet<>(order).size() != order.size()) throw new AssertionError("coverage");
        int previous = -1;
        for (long key : order) {
            int x = WorldEngine.getX(key), z = WorldEngine.getZ(key) + 1;
            int distance = x*x + z*z;
            if (distance < previous || distance > 42*42) throw new AssertionError("out of order");
            previous = distance;
        }
        if (frames != (order.size()+39)/40) throw new AssertionError("lost throughput");
    }

    static void travel() {
        var live = new HashSet<Long>();
        var tracker = new RenderDistanceTracker(3, -1, 0,
                p -> { if (!live.add(p)) throw new AssertionError("duplicate add"); },
                p -> { if (!live.remove(p)) throw new AssertionError("unmatched remove"); });
        tracker.setRenderDistance(9);
        tracker.setCenterAndProcess(300, 400);
        tracker.setCenterAndProcess(-600, 990);
        tracker.setRenderDistance(5);
        tracker.setCenterAndProcess(30000, 30000);
        tracker.setRenderDistance(3);
        for (int i = 0; tracker.setCenterAndProcess(-512.5, -0.5); i++) {
            if (i > 500) throw new AssertionError("queue failed to drain");
        }
        var expected = new HashSet<Long>();
        for (int x=-3; x<=3; x++) for (int z=-3; z<=3; z++) if (x*x+z*z<=9)
            for (int y=-1; y<=0; y++) expected.add(WorldEngine.getWorldSectionId(4, x-2, y, z-1));
        if (!live.equals(expected)) throw new AssertionError("wrong ring at negative fractional coordinates");
    }
}
