// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.function.IntToLongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the rule for filing a box in a {@code Prism} costs and answers: the shipped one (a limit of 4 prisms,
 * {@code Prism.MOST_PRISMS_PER_BOX}, with coarsening stopped two levels past the box's size level), limits of 2, 4, 8
 * and 16 alone, and a floor at the size level; the figures are in {@code lucien/doc/PRISM_API.md}. It prints, for each
 * scene, the
 * prisms the boxes are filed in, the time of each operation under each filing rule, the sizes of the answers that go by
 * prism and what the occlusion cull hides; and it fails if an entity query answers differently under two rules.
 * <p>
 * Run it by name, with assertions off:
 * {@code ./mvnw test -pl lucien -Dtest=PrismBoxLimitTimingTest -DenableAssertions=false}. {@code -Dprism.limit.scene=}
 * takes the scenes whose names hold the text, so that a run can be kept short.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Timeout(1700)
class PrismBoxLimitTimingTest {

    /**
     * A limit on the prisms a box takes, and how many levels past the box's size level it may make the box coarser to
     * keep it: {@link #OFF} for no such floor.
     */
    private record Rule(String name, int limit, int levelsPastBoxSize, boolean fromFootprint) {
        private Rule(String name, int limit, int levelsPastBoxSize) {
            this(name, limit, levelsPastBoxSize, false);
        }
    }

    private static final int    OFF    = Integer.MAX_VALUE;
    /**
     * The first is the shipped rule, 4 with a floor two levels past the size level (C2): ratios are taken against it.
     * C0 has the floor at the size level, and the L rules are a limit alone. F2 is a rule measured and not shipped: C2
     * with the size level set by the x and y widths, and the floor stopping only at 12 prisms or fewer.
     */
    private static final Rule[] RULES  = { new Rule("C2", 4, 2), new Rule("L4", 4, OFF), new Rule("L2", 2, OFF),
                                           new Rule("L8", 8, OFF), new Rule("L16", 16, OFF), new Rule("C0", 4, 0),
                                           new Rule("F2", 4, 2, true) };
    private static final int   PASSES = 3;
    private static final int   WARM   = 2;
    private static final int   ROUNDS = 9;
    /** The slabs put among the nearer entities of the occlusion scene. */
    private static final int   SLABS  = 12;

    /** Where the boxes are and how they are shaped. */
    private enum Placement {
        /** Cubes, centres uniform in the world. */
        UNIFORM,
        /** Thin in z: the z half-width a hundredth of the others. */
        FLAT,
        /** Thin in x and y: their half-widths a hundredth of the z one. */
        LONG,
        /** Two wide in x and y and tall in z, about the central axis: the z half-width is the scene's. */
        TALL,
        /** As {@link #TALL}, centres uniform in the world. */
        TALL_UNIFORM,
        /** Cubes about the world's central axis: x and y within a half-width of the middle. */
        AXIS,
        /** Cubes about the world's mid-planes: one coordinate, taken at random, within a half-width of the middle. */
        PLANES
    }

    private record Scene(String name, float world, byte level, Placement placement, float minHalf, float maxHalf,
                         int n) {
    }

    private static final Scene[] SCENES = {
    new Scene("large world, small boxes", 65_536, (byte) 5, Placement.UNIFORM, 1, 100, 10_000),
    new Scene("large world, large boxes", 65_536, (byte) 5, Placement.UNIFORM, 1, 1000, 10_000),
    new Scene("small world, small boxes", 1, (byte) 10, Placement.UNIFORM, 0.0001f, 0.0004f, 10_000),
    new Scene("small world, large boxes", 1, (byte) 10, Placement.UNIFORM, 0.003f, 0.01f, 10_000),
    new Scene("flat boxes", 65_536, (byte) 5, Placement.FLAT, 100, 1000, 10_000),
    new Scene("long boxes", 65_536, (byte) 5, Placement.LONG, 100, 1000, 10_000),
    new Scene("boxes on the central axis", 65_536, (byte) 5, Placement.AXIS, 1, 1000, 10_000),
    new Scene("boxes on the mid-planes", 65_536, (byte) 5, Placement.PLANES, 1, 1000, 10_000),
    new Scene("tall boxes on the central axis", 1024, (byte) 5, Placement.TALL, 128, 128, 10_000),
    new Scene("tall boxes spread evenly", 1024, (byte) 5, Placement.TALL_UNIFORM, 128, 128, 10_000) };

    private static Point3f point(Random random, float world) {
        return new Point3f(world * (0.02f + 0.96f * random.nextFloat()), world * (0.02f + 0.96f * random.nextFloat()),
                           world * (0.02f + 0.96f * random.nextFloat()));
    }

    private static Prism<LongEntityID, String> empty(Scene s, Rule rule) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), s.world(), 21);
        try {
            var field = Prism.class.getDeclaredField("mostPrismsPerBox");
            field.setAccessible(true);
            field.setInt(index, rule.limit());
            var past = Prism.class.getDeclaredField("levelsPastBoxSize");
            past.setAccessible(true);
            past.setInt(index, rule.levelsPastBoxSize());
            var footprint = Prism.class.getDeclaredField("sizeLevelFromFootprint");
            footprint.setAccessible(true);
            footprint.setBoolean(index, rule.fromFootprint());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return index;
    }

    private static Prism<LongEntityID, String> build(Scene s, Rule rule) {
        var index = empty(s, rule);
        var random = new Random(42);
        var middle = s.world() / 2;
        for (int i = 0; i < s.n(); i++) {
            var p = point(random, s.world());
            var h = s.minHalf() + random.nextFloat() * (s.maxHalf() - s.minHalf());
            var half = new Vector3f(h, h, h);
            switch (s.placement()) {
                case UNIFORM -> {
                }
                case FLAT -> half.z = h / 100;
                case LONG -> {
                    half.x = h / 100;
                    half.y = h / 100;
                }
                case TALL -> {
                    half.x = 1;
                    half.y = 1;
                    p.x = middle + (2 * random.nextFloat() - 1);
                    p.y = middle + (2 * random.nextFloat() - 1);
                }
                case TALL_UNIFORM -> {
                    half.x = 1;
                    half.y = 1;
                }
                case AXIS -> {
                    p.x = middle + (2 * random.nextFloat() - 1) * h;
                    p.y = middle + (2 * random.nextFloat() - 1) * h;
                }
                case PLANES -> {
                    var off = middle + (2 * random.nextFloat() - 1) * h;
                    var axis = random.nextInt(3);
                    if (axis == 0) {
                        p.x = off;
                    } else if (axis == 1) {
                        p.y = off;
                    } else {
                        p.z = off;
                    }
                }
            }
            index.insert(new LongEntityID(i), p, s.level(), "e", new EntityBounds(p, half.x, half.y, half.z));
        }
        return index;
    }

    /** The camera of the occlusion cull: outside the world, on its axis, looking in along z. */
    private record Camera(Point3f eye, Frustum3D frustum, float[] view, float[] projection) {
        private static Camera of(float world) {
            var eye = new Point3f(0.5f * world, 0.5f * world, -1.5f * world);
            var target = new Point3f(0.5f * world, 0.5f * world, 0.5f * world);
            var frustum = Frustum3D.createPerspective(eye, target, new Vector3f(0, 1, 0), (float) Math.toRadians(30), 1,
                                                      0.1f * world, 10 * world);
            return new Camera(eye, frustum, DsocOcclusionScene.viewMatrix(eye, target),
                              DsocOcclusionScene.perspective(30, 1, 0.1f * world, 10 * world));
        }
    }

    /**
     * The scene's entities with {@value #SLABS} thin slabs among the nearer ones (slab centres at 0.05 to 0.3 of the
     * world in z, entity centres at 0.02 to 0.98), which hide part of what the camera's frustum holds, and the
     * occlusion cull of it.
     */
    private static DsocController<?, LongEntityID, String> occluded(Scene s, Rule rule, Camera camera) throws Exception {
        var index = build(s, rule);
        var random = new Random(43);
        var w = s.world();
        for (int i = 0; i < SLABS; i++) {
            var centre = new Point3f(w * (0.2f + 0.6f * random.nextFloat()), w * (0.2f + 0.6f * random.nextFloat()),
                                     w * (0.05f + 0.25f * random.nextFloat()));
            var slab = new EntityBounds(centre, w * (0.08f + 0.12f * random.nextFloat()),
                                        w * (0.08f + 0.12f * random.nextFloat()), w * 0.005f);
            index.insert(new LongEntityID(s.n() + i), centre, s.level(), "slab", slab);
        }
        var largest = 2 * s.maxHalf();
        // no box of the scene is an occluder: the slabs are
        var tall = s.placement() == Placement.TALL || s.placement() == Placement.TALL_UNIFORM;
        var boxVolume = tall ? 2 * 2 * largest : largest * largest * largest;
        index.enableDSOC(DSOCConfiguration.defaultConfig()
                                          .withEnabled(true)
                                          .withEnableHierarchicalOcclusion(true)
                                          .withMinOccluderVolume(boxVolume), 512, 512);
        index.updateCamera(camera.view(), camera.projection(), camera.eye());
        index.forceZBufferActivation();
        return DsocOcclusionCorrectnessTest.controllerOf(index);
    }

    /** Every limit in every round, the order rotating; the median and ratio to the first limit of each. */
    private static void time(String scene, String row, int operations, List<IntToLongFunction> byLimit) {
        var times = new double[RULES.length][ROUNDS];
        var found = new long[RULES.length];
        for (int r = 0; r < WARM + ROUNDS; r++) {
            for (int j = 0; j < RULES.length; j++) {
                int k = (j + r) % RULES.length;
                var start = System.nanoTime();
                var f = byLimit.get(k).applyAsLong(r);
                var elapsed = (System.nanoTime() - start) / 1000.0 / operations;
                if (r >= WARM) {
                    times[k][r - WARM] = elapsed;
                    found[k] += f;
                }
            }
        }
        var line = new StringBuilder("PRISM-LIMIT TIME | " + scene + " | " + row);
        for (int k = 0; k < RULES.length; k++) {
            var ratios = new double[ROUNDS];
            for (int r = 0; r < ROUNDS; r++) {
                ratios[r] = times[k][r] / times[0][r];
            }
            var sorted = times[k].clone();
            Arrays.sort(sorted);
            Arrays.sort(ratios);
            line.append(String.format(" | %s us=%.3f to4=%.2f found=%.1f", RULES[k].name(), sorted[ROUNDS / 2],
                                      ratios[ROUNDS / 2], found[k] / (double) (ROUNDS * operations)));
        }
        System.out.println(line);
    }

    private static List<IntToLongFunction> each(java.util.function.IntFunction<IntToLongFunction> byLimit) {
        var all = new ArrayList<IntToLongFunction>();
        for (int k = 0; k < RULES.length; k++) {
            all.add(byLimit.apply(k));
        }
        return all;
    }

    private static Spatial.Cube cube(Random random, float world) {
        var p = point(random, world);
        return new Spatial.Cube(p.x, p.y, p.z, world * 0.05f);
    }

    private static Frustum3D narrow(Point3f eye, Point3f at, float world) {
        return Frustum3D.createPerspective(eye, at, new Vector3f(0, 1, 0), (float) Math.toRadians(12), 1, world * 1e-4f,
                                           world * 2);
    }

    private static Point3f eyeFor(Point3f at, float world) {
        return new Point3f(at.x, at.y, at.z + 0.45f * world);
    }

    private static Ray3D ray(Random random, float world) {
        var origin = point(random, world);
        origin.z = 0;
        var direction = new Vector3f(point(random, world));
        direction.sub(origin);
        return new Ray3D(origin, direction);
    }

    private static TreeSet<Long> values(List<LongEntityID> ids) {
        var set = new TreeSet<Long>();
        ids.forEach(i -> set.add(i.getValue()));
        return set;
    }

    private static TreeSet<String> pairs(Prism<LongEntityID, String> index, Spatial.Cube region) {
        var pairs = new TreeSet<String>();
        index.findCollisionsInRegion(region).forEach(c -> pairs.add(pair(c.entityId1(), c.entityId2())));
        return pairs;
    }

    private static TreeSet<String> pairs(Prism<LongEntityID, String> index, LongEntityID id) {
        var pairs = new TreeSet<String>();
        index.findCollisions(id).forEach(c -> pairs.add(pair(c.entityId1(), c.entityId2())));
        return pairs;
    }

    private static String pair(LongEntityID a, LongEntityID b) {
        return Math.min(a.getValue(), b.getValue()) + "-" + Math.max(a.getValue(), b.getValue());
    }

    /** Where no box is much taller than it is wide, the rule not shipped files as the shipped one does. */
    @Test
    void theFootprintRuleFilesBoxesNotTallerThanWideAlike() {
        for (var s : SCENES) {
            var shipped = build(s, RULES[0]);
            var other = build(s, RULES[RULES.length - 1]);
            var differ = 0;
            var entries = 0L;
            var otherEntries = 0L;
            for (int i = 0; i < s.n(); i++) {
                var id = new LongEntityID(i);
                var cells = shipped.getEntityLocations(id);
                var otherCells = other.getEntityLocations(id);
                differ += cells.equals(otherCells) ? 0 : 1;
                entries += cells.size();
                otherEntries += otherCells.size();
            }
            System.out.printf("PRISM-LIMIT FOOTPRINT | %s | boxes filed differently=%d of %d | listings %d and %d%n",
                              s.name(), differ, s.n(), entries, otherEntries);
            if (s.placement() == Placement.UNIFORM || s.placement() == Placement.AXIS
            || s.placement() == Placement.PLANES || s.placement() == Placement.FLAT) {
                assertEquals(0, differ, s.name());
            }
        }
    }

    @Test
    void theLimitsCostAndAnswer() throws Exception {
        var wanted = System.getProperty("prism.limit.scene", "");
        var measured = 0;
        for (var s : SCENES) {
            if (s.name().contains(wanted)) {
                measure(s);
                measured++;
            }
        }
        assertTrue(measured > 0, "no scene's name holds '" + wanted + "'");
    }

    @SuppressWarnings("unchecked")
    private static void measure(Scene s) throws Exception {
        System.out.println("PRISM-LIMIT SCENE | " + s);
        Prism<LongEntityID, String>[] index = new Prism[RULES.length];
        DsocController<?, LongEntityID, String>[] occlusion = new DsocController[RULES.length];
        var camera = Camera.of(s.world());
        for (int k = 0; k < RULES.length; k++) {
            index[k] = build(s, RULES[k]);
            var entries = 0L;
            var coarser = 0;
            var root = 0;
            var widest = 0;
            for (int i = 0; i < s.n(); i++) {
                var locations = index[k].getEntityManager().getEntityLocations(new LongEntityID(i));
                entries += locations.size();
                widest = Math.max(widest, locations.size());
                var level = locations.iterator().next().getLevel();
                coarser += level < s.level() ? 1 : 0;
                root += level == 0 ? 1 : 0;
            }
            System.out.printf("PRISM-LIMIT SHAPE | %s | %s prisms=%d perBox=%.2f widest=%d coarser=%d root=%d%n",
                              s.name(), RULES[k].name(), index[k].nodeCount(), entries / (double) s.n(), widest, coarser,
                              root);
            occlusion[k] = occluded(s, RULES[k], camera);
        }

        for (int pass = 1; pass <= PASSES; pass++) {
            var scene = s.name() + " | pass " + pass;
            // queries no earlier pass has asked: an index keeps the answers of its k-nearest queries
            var fresh = 100_000 * pass;
            time(scene, "insert", s.n(), each(k -> r -> build(s, RULES[k]).nodeCount()));
            time(scene, "region", 20, each(k -> r -> {
                var random = new Random(2000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index[k].entitiesInRegion(cube(random, s.world())).size();
                }
                return found;
            }));
            time(scene, "frustum cull", 20, each(k -> r -> {
                var random = new Random(3000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 20; i++) {
                    var at = point(random, s.world());
                    var from = eyeFor(at, s.world());
                    found += index[k].frustumCullVisible(narrow(from, at, s.world()), from).size();
                }
                return found;
            }));
            time(scene, "ray", 20, each(k -> r -> {
                var random = new Random(4000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index[k].rayIntersectAll(ray(random, s.world())).size();
                }
                return found;
            }));
            time(scene, "k-nearest", 20, each(k -> r -> {
                var random = new Random(5000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index[k].kNearestNeighbors(point(random, s.world()), 10, Float.MAX_VALUE).size();
                }
                return found;
            }));
            time(scene, "collisions of one entity", 20, each(k -> r -> {
                var random = new Random(6000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index[k].findCollisions(new LongEntityID(random.nextInt(s.n()))).size();
                }
                return found;
            }));
            time(scene, "collisions in a region", 2, each(k -> r -> {
                var random = new Random(7000 + r + fresh);
                long found = 0;
                for (int i = 0; i < 2; i++) {
                    found += index[k].findCollisionsInRegion(cube(random, s.world())).size();
                }
                return found;
            }));
            time(scene, "occlusion cull", 2, each(k -> r -> {
                long found = 0;
                for (int i = 0; i < 2; i++) {
                    found += occlusion[k].frustumCullVisibleWithDSOC(camera.frustum(), camera.eye()).size();
                }
                return found;
            }));
        }
        compare(s, index);
        hidden(s, occlusion, camera);
    }

    /** What the frustum of the occlusion cull holds, by the standard cull, and how much of it the slabs hide. */
    private static void hidden(Scene s, DsocController<?, LongEntityID, String>[] occlusion, Camera camera)
    throws Exception {
        var most = 0;
        for (int k = 0; k < RULES.length; k++) {
            var plain = build(s, RULES[k]);
            var holds = plain.frustumCullVisible(camera.frustum(), camera.eye()).size();
            var shown = DsocOcclusionCorrectnessTest.ids(
            occlusion[k].frustumCullVisibleWithDSOC(camera.frustum(), camera.eye()));
            shown.removeIf(id -> id.getValue() >= s.n());
            System.out.printf("PRISM-LIMIT DSOC | %s | %s entities=%d in-frustum=%d shown=%d hidden=%.1f%%%n",
                              s.name(), RULES[k].name(), s.n(), holds, shown.size(),
                              100.0 * (holds - shown.size()) / Math.max(1, holds));
            most = Math.max(most, holds - shown.size());
        }
        assertTrue(most > 0, s.name() + ": the slabs hide something at one limit at least");
    }

    /**
     * The entity queries answer alike at every limit, or this fails; the sizes of the answers that go by prism, which do
     * not, are printed.
     */
    private static void compare(Scene s, Prism<LongEntityID, String>[] index) {
        var random = new Random(77);
        var byPrism = new long[3][RULES.length];
        var queries = 100;
        for (int q = 0; q < queries; q++) {
            var c = cube(random, s.world());
            var at = point(random, s.world());
            var from = eyeFor(at, s.world());
            var frustum = narrow(from, at, s.world());
            var ray = ray(random, s.world());
            var near = point(random, s.world());
            var id = new LongEntityID(random.nextInt(s.n()));
            var region = values(index[0].entitiesInRegion(c).stream().toList());
            var culled = values(index[0].frustumCullVisible(frustum, from).stream().map(x -> x.entityId()).toList());
            var hit = values(index[0].rayIntersectAll(ray).stream().map(x -> x.entityId()).toList());
            var knn = index[0].kNearestNeighbors(near, 10, Float.MAX_VALUE);
            var touching = pairs(index[0], id);
            var inRegion = q < 10 ? pairs(index[0], c) : null;
            for (int k = 0; k < RULES.length; k++) {
                var where = s.name() + " at " + RULES[k].name() + ", query " + q;
                if (k > 0) {
                    assertEquals(region, values(index[k].entitiesInRegion(c).stream().toList()), where + ": region");
                    assertEquals(culled, values(index[k].frustumCullVisible(frustum, from)
                                                        .stream()
                                                        .map(x -> x.entityId())
                                                        .toList()), where + ": frustum");
                    assertEquals(hit, values(index[k].rayIntersectAll(ray).stream().map(x -> x.entityId()).toList()),
                                 where + ": ray");
                    assertEquals(knn, index[k].kNearestNeighbors(near, 10, Float.MAX_VALUE), where + ": k-nearest");
                    assertEquals(touching, pairs(index[k], id), where + ": collisions");
                    if (inRegion != null) {
                        assertEquals(inRegion, pairs(index[k], c), where + ": collisions in region");
                    }
                }
                var bounding = new TreeSet<Long>();
                index[k].bounding(c).forEach(n -> n.entityIds().forEach(i -> bounding.add(i.getValue())));
                byPrism[0][k] += bounding.size();
                var node = index[k].enclosing(c);
                byPrism[1][k] += node == null ? 0 : node.entityIds().size();
                byPrism[2][k] += index[k].lookup(at, s.level()).size();
            }
        }
        var names = new String[] { "bounding", "enclosing", "lookup" };
        for (int j = 0; j < names.length; j++) {
            var line = new StringBuilder("PRISM-LIMIT ANSWERS | " + s.name() + " | " + names[j]);
            for (int k = 0; k < RULES.length; k++) {
                line.append(String.format(" | %s %.2f", RULES[k].name(), byPrism[j][k] / (double) queries));
            }
            System.out.println(line);
        }
    }
}
