// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SpatialIndex.RayIntersection;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ray queries report every entity a scan of all of them reports: an entity with bounds is hit when the ray meets its
 * box, a point when the ray passes within 0.1 of it, whatever cell it is filed in. The oracle does that arithmetic in
 * {@code double} and leaves out the entities the ray only grazes.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class RayEntityOracleTest {

    enum Index {
        OCTREE(16, 17), TETREE(16, 17), SFC_ARRAY(16, 17), PYRAMID(16, 17), PRISM_UNIT(1, 2), PRISM(16, 2);

        /** Positions are multiples of a sixteenth of this, give or take a little: on the faces of the cells. */
        private final float span;
        /** The level of cells a sixteenth of the span wide, or coarser. */
        private final int   level;

        Index(float span, int level) {
            this.span = span;
            this.level = level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 21);
                case PRISM_UNIT, PRISM -> new Prism<LongEntityID, String>(ids, span, 21);
            };
        }
    }

    private record Item(Point3f position, EntityBounds bounds, byte level) {
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void rayQueriesReportWhatAScanOfTheEntitiesReports(Index kind) {
        for (int pass = 0; pass < 6; pass++) {
            // each seed as the index comes, and with boxes filed in coarser cells under a small spanning limit
            var seed = pass / 2;
            var limited = pass % 2 == 1;
            var random = new Random(seed);
            var index = limited ? SmallSpanLimit.apply(kind.create()) : kind.create();
            var items = fill(kind, index, random);
            if (limited) {
                // points are filed where they are put: only a box shows what the limit does
                var boxes = items.keySet().stream().filter(id -> items.get(id).bounds != null).toList();
                assertTrue(SmallSpanLimit.spansWithin(index, boxes), "the boxes are spanned within the limit");
                assertTrue(boxes.stream()
                                .anyMatch(id -> SmallSpanLimit.filedCoarser(index, id, items.get(id).level)),
                           "a box filed coarser");
            }
            if (!limited && (kind == Index.OCTREE || kind == Index.TETREE)) {
                // the rays go through split trees: a split has moved entities below the level they were filed at
                assertTrue(items.entrySet()
                                .stream()
                                .anyMatch(item -> index.getEntityManager()
                                                       .getEntityLocations(item.getKey())
                                                       .stream()
                                                       .anyMatch(key -> key.getLevel() > item.getValue().level)),
                           "split");
            }
            var all = new ArrayList<>(items.keySet());
            var missed = new ArrayList<String>();
            var missedWithin = new ArrayList<String>();
            var late = new ArrayList<String>();
            var hits = 0;
            for (int r = 0; r < 200; r++) {
                var ray = ray(kind, items.get(all.get(random.nextInt(all.size()))).position, random);
                var expected = new HashSet<LongEntityID>();
                var nearest = Double.POSITIVE_INFINITY;
                for (var id : all) {
                    var distance = distance(ray, items.get(id));
                    if (distance >= 0) {
                        expected.add(id);
                        nearest = Math.min(nearest, distance);
                    }
                }
                hits += expected.size();

                var everyHit = index.rayIntersectAll(ray);
                everyHit.forEach(hit -> assertTrue(Float.isFinite(hit.normal().lengthSquared()), () -> "" + hit.normal()));
                var found = ids(everyHit);
                record(missed, ray, expected, found, items);
                var within = kind.span * 3;
                var expectedWithin = new HashSet<>(expected);
                expectedWithin.removeIf(id -> distance(ray, items.get(id)) > within - 0.001);
                record(missedWithin, ray, expectedWithin, ids(index.rayIntersectWithin(ray, within)), items);
                if (!expected.isEmpty()) {
                    var first = index.rayIntersectFirst(ray);
                    var bound = nearest + 0.001;
                    if (first.isEmpty() || first.get().distance() > bound) {
                        late.add(ray + ": " + first.map(RayIntersection::distance).orElse(null) + " not " + nearest);
                    }
                }
            }
            assertTrue(hits > 500, "the rays hit: " + hits);
            var run = (limited ? "limited, " : "") + "seed " + seed + ", of " + hits + " hits";
            assertEquals(List.of(), head(missed), () -> run + ": rayIntersectAll missed " + missed.size());
            assertEquals(List.of(), head(missedWithin),
                         () -> run + ": rayIntersectWithin missed " + missedWithin.size());
            assertEquals(List.of(), head(late), () -> run + ": rayIntersectFirst passed a nearer hit " + late.size());
        }
    }

    private static List<String> head(List<String> list) {
        return list.subList(0, Math.min(3, list.size()));
    }

    private static void record(List<String> missed, Ray3D ray, Set<LongEntityID> expected, Set<LongEntityID> found,
                               Map<LongEntityID, Item> items) {
        for (var id : expected) {
            if (!found.contains(id)) {
                missed.add(ray + " missed " + items.get(id));
            }
        }
    }

    private static Set<LongEntityID> ids(List<RayIntersection<LongEntityID, String>> intersections) {
        var ids = new HashSet<LongEntityID>();
        intersections.forEach(i -> ids.add(i.entityId()));
        return ids;
    }

    private static Map<LongEntityID, Item> fill(Index kind, AbstractSpatialIndex<?, LongEntityID, String> index,
                                                Random random) {
        var items = new LinkedHashMap<LongEntityID, Item>();
        var step = kind.span / 16;
        while (items.size() < 300) {
            // beside a face of the cells, in the lower triangle: the prism's world
            var x = random.nextInt(11) + 1;
            var y = random.nextInt(12 - x) + 1;
            var position = new Point3f(x * step + (random.nextFloat() - 0.5f) * 0.02f * step,
                                       y * step + (random.nextFloat() - 0.5f) * 0.02f * step,
                                       (random.nextInt(14) + 1) * step + random.nextFloat() * 0.5f * step);
            var level = (byte) (kind.level + random.nextInt(4));
            var id = new LongEntityID(items.size() + 1);
            EntityBounds bounds = null;
            if (items.size() % 5 == 0) {
                var half = step * (0.1f + random.nextFloat() * 1.5f);
                bounds = new EntityBounds(
                new Point3f(Math.max(0, position.x - half), Math.max(0, position.y - half),
                            Math.max(0, position.z - half)),
                new Point3f(position.x + half, position.y + half, position.z + half));
                index.insert(id, position, level, "box", bounds);
            } else {
                index.insert(id, position, level, "point");
            }
            items.put(id, new Item(position, bounds, level));
        }
        return items;
    }

    /** A ray from somewhere in the domain to a place within a few tenths of an entity. */
    private static Ray3D ray(Index kind, Point3f near, Random random) {
        var origin = new Point3f(random.nextFloat() * kind.span, random.nextFloat() * kind.span,
                                 random.nextFloat() * kind.span);
        var target = new Vector3f(near.x + (random.nextFloat() - 0.5f) * 0.3f - origin.x,
                                  near.y + (random.nextFloat() - 0.5f) * 0.3f - origin.y,
                                  near.z + (random.nextFloat() - 0.5f) * 0.3f - origin.z);
        target.normalize();
        return new Ray3D(origin, target);
    }

    /** The distance along the ray at which it hits, or -1 for a miss or a graze. */
    private static double distance(Ray3D ray, Item item) {
        double[] o = { ray.origin().x, ray.origin().y, ray.origin().z };
        double[] d = { ray.direction().x, ray.direction().y, ray.direction().z };
        var length = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
        for (int i = 0; i < 3; i++) {
            d[i] /= length;
        }
        if (item.bounds == null) {
            double[] c = { item.position.x, item.position.y, item.position.z };
            double along = 0;
            double square = 0;
            for (int i = 0; i < 3; i++) {
                along += (c[i] - o[i]) * d[i];
                square += (c[i] - o[i]) * (c[i] - o[i]);
            }
            var radius = 0.1 - 0.001;
            if (square <= radius * radius) {
                return 0;
            }
            var off = square - along * along;
            return along < 0 || off > radius * radius ? -1 : along - Math.sqrt(radius * radius - off);
        }
        var min = item.bounds.getMin();
        var max = item.bounds.getMax();
        double[] low = { min.x, min.y, min.z };
        double[] high = { max.x, max.y, max.z };
        double enter = 0;
        double leave = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 3; i++) {
            var inset = Math.min(0.001, (high[i] - low[i]) / 4);
            var t1 = (low[i] + inset - o[i]) / d[i];
            var t2 = (high[i] - inset - o[i]) / d[i];
            enter = Math.max(enter, Math.min(t1, t2));
            leave = Math.min(leave, Math.max(t1, t2));
        }
        return enter <= leave ? enter : -1;
    }
}
