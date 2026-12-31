// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.motion.Contact;
import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Kind;
import com.hellblazer.luciferase.simulation.animals.local.LocalWorld.Type;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-026 L3. Short, unpaced samples after a separate warmup. Setup and teardown excluded.
 * Tick and event demos start with the same positions and species but have different behaviours.
 * Backlog is the worst overrun of a 50 ms cut against elapsed wall time from the start of the
 * sample. This bounded controller does not measure a paced controller's delivery latency.
 * Allocation includes all threads in the test JVM, including Prime-Mover workers.
 */
@Tag("performance")
class EventCostTest {
    private static final Clock CLOCK = Clock.system();
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final long SEED = 42;
    private static final Vec3 ZERO = new Vec3(0, 0, 0);

    private enum Scene { SPARSE, CROWDED, REST, BURST, BOUNDARY }

    private record Start(Kind kind, Vec3 point) {
        static Start copy(EntityRecord r) {
            var p = r.position();
            return new Start(r.type() == EntityType.PREY ? Kind.PREY : Kind.HUNTER, new Vec3(p.x, p.y, p.z));
        }
    }

    @Test
    void controllerCost() throws Exception {
        compare(500, Scene.CROWDED, "warmup");
        for (int n : new int[]{2_000, 10_000}) {
            compare(n, Scene.SPARSE, "sample");
            compare(n, Scene.CROWDED, "sample");
        }
    }

    private static void compare(int n, Scene scene, String phase) throws Exception {
        int side = scene == Scene.SPARSE ? 2048 : 1024;
        int hunters = n * 18 / 1000;
        var config = new PredatorPreyGridSimulation.Config(SEED, side, 0, 0, 0, n - hunters, hunters,
                                                           300, 170, 20, 300, 1);
        List<Start> initial;
        try (var tick = new PredatorPreyGridSimulation(config)) {
            initial = tick.grid().getAllBubbles().stream().flatMap(b -> b.getAllEntityRecords().stream())
                          .sorted(Comparator.comparing(EntityRecord::id)).map(Start::copy).toList();
            assertEquals(n, initial.size());
            long decisions = 0;
            var sample = new Sample();
            for (int i = 1; i <= 2; i++) {
                decisions += tick.preyCount() + tick.hunterCount();
                tick.tick();
                sample.cut(i);
            }
            assertEquals(2, tick.currentTick());
            assertTrue(decisions >= n);
            sample.report(phase, "tick", scene, n, "decisions", decisions);
        }
        local(initial, side, scene, phase);
        if (scene == Scene.SPARSE) {
            local(initial, side, Scene.REST, phase);
            local(initial, side, Scene.BURST, phase);
            local(initial, side, Scene.BOUNDARY, phase);
        }
    }

    private static void local(List<Start> initial, int side, Scene scene, String phase) throws Exception {
        // Burst and boundary differ only in cell width (64 vs 16). First decisions span 1–50 ms and repeat 50 ms later.
        boolean burst = scene == Scene.BURST || scene == Scene.BOUNDARY;
        Behaviour behaviour = burst ? view -> {
            double speed = view.self().kind() == Kind.PREY ? DemoScale.PREY_BURST : DemoScale.HUNTER_BURST;
            double vx = view.self().position().x() < side / 2.0 ? speed : -speed;
            return new Behaviour.Decision(new Vec3(vx, 0, 0), 51, 50, 0);
        } : Behaviour.demo();
        // Keep the resting population fixed while exercising every real birth timer and draw.
        var e = Ecology.DEFAULT;
        var rules = scene == Scene.REST
            ? new Ecology(e.drainSeconds(), e.torporDrain(), e.mealEnergy(), e.satiatedEnergy(), e.maxEnergy(),
                          e.birthEnergy(), e.birthCompany(), 0, e.preyBirthCrowd()) : e;
        int n = initial.size();
        var grid = new Grid(ZERO, side, scene == Scene.BOUNDARY ? 7 : 5);
        try (var world = new LocalWorld(grid, SEED, rules, behaviour)) {
            world.setTracing(false);
            long id = 0;
            for (var record : initial) {
                id++;
                world.add(id, record.kind(), record.point(), scene == Scene.REST ? 0 : 1 + id % 50);
            }
            int cuts = scene == Scene.REST ? 20 : 2;
            var sample = new Sample();
            for (int i = 1; i <= cuts; i++) {
                world.runThrough(i * 50L);
                sample.cut(i);
            }
            if (scene == Scene.REST) {
                assertEquals(20L * n, world.count(Type.CHECK));
                assertEquals(0, world.count(Type.DECIDE));
            } else if (burst) {
                // The first newborn cannot decide before 101 ms. The fixture has no captures.
                assertEquals(2L*n,world.count(Type.DECIDE));
                assertEquals(2L*n,world.count(Type.CHECK));
            } else {
                assertTrue(world.count(Type.DECIDE) >= n);
            }
            if (scene == Scene.BOUNDARY) assertTrue(world.count(Type.CROSS) > 0);
            long events = world.counts.values().stream().mapToLong(Long::longValue).sum();
            sample.report(phase, "local", scene, n, "events", events);
            var rates = new EnumMap<Type, Long>(Type.class);
            world.counts.forEach((kind, count) -> rates.put(kind, count * 20 / cuts));
            System.out.printf(Locale.ROOT,
                "%s local %s n=%d perSimSec=%s predictions/simSec=%d cancellations/simSec=%d "
                + "queries/simSec=%d peakPending=%d networkMessages=0 controlMessages=0%n",
                phase, scene, n, rates, world.predictions * 20 / cuts, world.cancellations() * 20 / cuts,
                world.index.stats().queries() * 20 / cuts, world.agenda.peak());
        }
    }

    private static final class Sample {
        private final long allocated = MEMORY.getTotalThreadAllocatedBytes();
        private final long start = CLOCK.nanoTime();
        private long elapsed, backlog, simulated;

        void cut(int index) {
            elapsed = CLOCK.nanoTime() - start;
            simulated = index * 50_000_000L;
            backlog = Math.max(backlog, elapsed - simulated);
        }

        void report(String phase, String engine, Scene scene, int n, String unit, long work) {
            long bytes = MEMORY.getTotalThreadAllocatedBytes() - allocated;
            assertTrue(allocated >= 0 && bytes >= 0, "JVM allocation accounting unavailable");
            double seconds = simulated / 1e9;
            System.out.printf(Locale.ROOT,
                "%s %s %s n=%d simMs=%.0f wallMs=%.2f simSec/wallSec=%.3f peakBacklogMs=%.2f "
                + "MiB/simSec=%.2f %s/simSec=%.0f %s/wallSec=%.0f%n",
                phase, engine, scene, n, seconds * 1000, elapsed / 1e6, simulated / (double) elapsed,
                backlog / 1e6, bytes / 1048576.0 / seconds, unit, work / seconds, unit, work * 1e9 / elapsed);
        }
    }

    @Test
    void declaredPairCost() {
        // One 50 ms leg per pair. Half pass through contact between endpoints, half miss.
        // Poll at the simulation quantum. These non-grazing contacts all last longer than 1 ms.
        var runner = new Leg(ZERO, new Vec3(120, 0, 0), 0, 50, 1, List.of());
        var targets = new Leg[10_000];
        for (int i = 0; i < targets.length; i++) {
            var point = new Vec3(2 + (i % 1000) * .002, i % 2 == 0 ? 0 : 2, 0);
            targets[i] = new Leg(point, ZERO, 0, 50, 1, List.of());
        }
        for (String phase : List.of("warmup", "sample")) {
            for (boolean predict : new boolean[]{true, false}) {
                int hits = 0;
                long start = CLOCK.nanoTime();
                for (int i = 0; i < targets.length; i++) {
                    var target = targets[i];
                    if (predict) {
                        if (Contact.predict(i + 1, runner, target, 0, 1, true).isPresent()) hits++;
                    } else {
                        for (long t = 0; t <= 50; t++) {
                            if (runner.at(t).distanceSquared(target.at(t)) <= 1) {
                                hits++;
                                break;
                            }
                        }
                    }
                }
                long elapsed = CLOCK.nanoTime() - start;
                assertEquals(targets.length / 2, hits);
                System.out.printf(Locale.ROOT, "%s %s pairs=%d hits=%d ns/pair=%.1f%n",
                                  phase, predict ? "predict" : "poll1ms", targets.length, hits,
                                  (double) elapsed / targets.length);
            }
        }
    }
}
