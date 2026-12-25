package com.hellblazer.luciferase.simulation.animation;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/** Temporary profile, not for commit. */
@Tag("performance")
class GhostFrameProfileTest {

    record Fixture(EnhancedBubble bubble, RealTimeController controller, EnhancedVolumeAnimator animator,
                   List<StringEntityID> ghosts) {
    }

    private static long sink;

    private static Fixture fixture(int ghosts, boolean inside) {
        var id = UUID.randomUUID();
        var controller = new RealTimeController(id, "probe", 100);
        var bubble = new EnhancedBubble(id, (byte) 10, 16L, controller);
        for (int i = 0; i < 100; i++) {
            bubble.addEntity("owned-" + i, new Point3f(0.1f + i * 0.005f, 0.1f, 0.1f), "content");
        }
        var ids = new ArrayList<StringEntityID>();
        for (int i = 0; i < ghosts; i++) {
            var ghost = new StringEntityID("ghost-" + i);
            ids.add(ghost);
            var at = inside ? new Point3f(0.1f + i * 0.005f, 0.1f, 0.1f) : new Point3f(0.5f + i * 0.005f, 0.5f, 0.5f);
            bubble.getGhostStateManager()
                  .updateGhost(UUID.randomUUID(), new EntityUpdateEvent(ghost, at, new Point3f(0.01f, 0.01f, 0f), 0L, 0L));
        }
        return new Fixture(bubble, controller, new EnhancedVolumeAnimator(bubble, controller), ids);
    }

    private static void time(String name, LongSupplier frame) {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final int frames = 2000;
        for (int p = 0; p < 40; p++) {
            for (int i = 0; i < frames; i++) sink += frame.getAsLong();
        }
        var ns = new double[15];
        var bytes = new double[15];
        for (int p = 0; p < ns.length; p++) {
            long a = threads.getCurrentThreadAllocatedBytes();
            long s = System.nanoTime();
            for (int i = 0; i < frames; i++) sink += frame.getAsLong();
            ns[p] = (System.nanoTime() - s) / (double) frames;
            bytes[p] = (threads.getCurrentThreadAllocatedBytes() - a) / (double) frames;
        }
        Arrays.sort(ns);
        Arrays.sort(bytes);
        System.out.printf("PROFILE %-46s %9.0f ns/frame %9.0f B/frame%n", name, ns[7], bytes[7]);
    }

    private static void samples(String name, LongSupplier frame) throws Exception {
        var path = Files.createTempFile("ghost", ".jfr");
        try (var recording = new Recording()) {
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(2));
            recording.start();
            long end = System.nanoTime() + Duration.ofSeconds(6).toNanos();
            while (System.nanoTime() < end) {
                for (int i = 0; i < 100; i++) sink += frame.getAsLong();
            }
            recording.stop();
            recording.dump(path);
        }
        var top = new HashMap<String, Integer>();
        var ours = new HashMap<String, Integer>();
        int total = 0;
        for (RecordedEvent event : RecordingFile.readAllEvents(path)) {
            if (!event.getEventType().getName().equals("jdk.ExecutionSample") || event.getStackTrace() == null) continue;
            var frames = event.getStackTrace().getFrames();
            total++;
            var leaf = frames.getFirst().getMethod();
            top.merge(leaf.getType().getName() + "." + leaf.getName(), 1, Integer::sum);
            for (var f : frames) {
                var m = f.getMethod();
                if (m.getType().getName().startsWith("com.hellblazer") && !m.getType().getName().contains("ProfileTest")) {
                    ours.merge(m.getType().getName().replaceAll(".*\\.", "") + "." + m.getName(), 1, Integer::sum);
                    break;
                }
            }
        }
        System.out.printf("SAMPLES %s: %d samples%n", name, total);
        report("leaf method", top, total);
        report("innermost project method", ours, total);
        Files.delete(path);
    }

    private static void report(String title, Map<String, Integer> counts, int total) {
        System.out.println("SAMPLES  by " + title);
        final int all = total;
        counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(10)
              .forEach(e -> System.out.printf("SAMPLES    %5.1f%% %s%n", 100.0 * e.getValue() / all, e.getKey()));
    }

    private static LongSupplier animated(Fixture f) {
        var i = new int[1];
        return () -> {
            f.animator().tick();
            f.bubble().tickGhosts((i[0]++ % 30) * 10L);
            return f.animator().getAnimatedEntities().size();
        };
    }

    @Test
    void profile() throws Exception {
        var none = fixture(0, false);
        var outside = fixture(100, false);
        var inside = fixture(100, true);
        var manager = outside.bubble().getGhostStateManager();

        for (var f : List.of(Map.entry("0 ghosts", none), Map.entry("100 ghosts outside bounds", outside),
                             Map.entry("100 ghosts inside bounds", inside))) {
            var fx = f.getValue();
            var i = new int[1];
            time("tick+tickGhosts, " + f.getKey(), () -> {
                fx.animator().tick();
                fx.bubble().tickGhosts((i[0]++ % 30) * 10L);
                return 1;
            });
            time("getAnimatedEntities, " + f.getKey(), () -> fx.animator().getAnimatedEntities().size());
            time("animated frame, " + f.getKey(), animated(fx));
        }
        time("part: getAllEntityRecords (100 owned)", () -> none.bubble().getAllEntityRecords().size());
        time("part: getActiveGhosts (100)", () -> manager.getActiveGhosts().size());
        time("part: getGhostPosition x100, outside", () -> {
            long n = 0;
            for (var id : outside.ghosts()) n += (long) manager.getGhostPosition(id, 100L).x;
            return n;
        });
        time("part: getGhostPosition x100, inside", () -> {
            long n = 0;
            for (var id : inside.ghosts()) n += (long) inside.bubble().getGhostStateManager().getGhostPosition(id, 100L).x;
            return n;
        });
        samples("animated frame, 0 ghosts", animated(none));
        samples("animated frame, 100 ghosts outside bounds", animated(outside));
    }
}
