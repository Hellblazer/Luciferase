// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.PlaneIntersection;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plane queries report every entity a scan of all of them reports, once, whatever cells it is filed in.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class PlaneEntityOracleTest {

    private static final float SPAN = 16_384;

    enum Index {
        OCTREE(9), TETREE(9), SFC_ARRAY(9), PYRAMID(9), PRISM(4);

        /** The coarsest of the three levels entities are filed at: cells 4096 wide, or 2048 in the prism index. */
        private final int level;

        Index(int level) {
            this.level = level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var spanning = EntitySpanningPolicy.withSpanning();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21, spanning);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 21, spanning);
                case PRISM -> new Prism<LongEntityID, String>(ids, 2 * SPAN, 21);
            };
        }
    }

    /** The signed distances of the nearest and the farthest point of an entity: the same for a point. */
    private record Reach(double low, double high) {
        boolean within(double distance) {
            return low <= distance && high >= -distance;
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void planeQueriesReportWhatAScanOfTheEntitiesReports(Index kind) {
        checkPlanes(kind, (byte) kind.level, false);
        checkPlanes(kind, (byte) kind.level, true);
    }

    /**
     * The same with the entities filed three levels coarser, so that an octree and a tetree split many levels down and
     * their split nodes hold nothing. The other three indexes split no node.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void planeQueriesOfADeeplySplitTreeReportTheSame(Index kind) {
        // no box is filed coarser in cells this wide, so the small spanning limit has no variant here
        checkPlanes(kind, (byte) (kind.level - 3), false);
    }

    /** No entity is within a negative distance, a box the plane crosses included. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aNegativeDistanceFindsNothing(Index kind) {
        var index = kind.create();
        var at = new Point3f(5000, 5000, 5000);
        var box = new LongEntityID(1);
        index.insert(box, at, (byte) kind.level, "box",
                     new EntityBounds(new Point3f(4900, 4900, 4900), new Point3f(5100, 5100, 5100)));
        index.insert(new LongEntityID(2), at, (byte) kind.level, "point on the plane");
        var plane = Plane3D.fromPointAndNormal(at, new Vector3f(1, 0, 0));

        assertTrue(index.planeIntersectWithinDistance(plane, 0).stream().anyMatch(hit -> hit.entityId().equals(box)),
                   "fixture: the plane crosses the box");
        assertEquals(List.of(), index.planeIntersectWithinDistance(plane, -1));
    }

    /** With {@code limited}, a small spanning limit files the boxes in coarser cells. */
    private void checkPlanes(Index kind, byte coarsest, boolean limited) {
        var random = new Random(0x5eed);
        var index = limited ? SmallSpanLimit.apply(kind.create()) : kind.create();
        var positions = new HashMap<LongEntityID, Point3f>();
        var boxes = new HashMap<LongEntityID, EntityBounds>();
        for (int i = 0; i < 400; i++) {
            var id = new LongEntityID(i);
            var p = new Point3f(1000 + random.nextFloat() * SPAN, 1000 + random.nextFloat() * SPAN,
                                1000 + random.nextFloat() * SPAN);
            EntityBounds bounds = null;
            if (i % 3 == 0) {
                var half = 1 + random.nextFloat() * (i % 6 == 0 ? 2000 : 200);
                bounds = new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                          new Point3f(p.x + half, p.y + half, p.z + half));
                boxes.put(id, bounds);
            }
            positions.put(id, p);
            index.insert(id, p, (byte) (coarsest + random.nextInt(3)), "e" + i, bounds);
        }
        if (limited) {
            assertTrue(SmallSpanLimit.spansWithin(index, boxes.keySet()), "the boxes are spanned within the limit");
            assertTrue(boxes.keySet()
                            .stream()
                            .anyMatch(id -> SmallSpanLimit.filedCoarser(index, id, coarsest)), "a box filed coarser");
        }
        if (!limited && coarsest < kind.level && (kind == Index.OCTREE || kind == Index.TETREE)) {
            assertTrue(index.nodes().anyMatch(node -> node.sfcIndex().getLevel() > coarsest + 2), "split deep");
        }

        var wrong = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            var normal = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            normal.normalize();
            var through = new Point3f(1000 + random.nextFloat() * SPAN, 1000 + random.nextFloat() * SPAN,
                                      1000 + random.nextFloat() * SPAN);
            var plane = Plane3D.fromPointAndNormal(through, normal);
            var reach = new HashMap<LongEntityID, Reach>();
            positions.forEach((id, p) -> reach.put(id, reach(plane, p, boxes.get(id))));
            float distance = 100 + random.nextFloat() * 1500;

            // entities the plane passes through: found at any tolerance
            var all = index.planeIntersectAll(plane);
            check(wrong, i + " all", all, reach, r -> r.low < -1 && r.high > 1);
            // and nothing that is off it; the slack is that of the float arithmetic at these coordinates
            var off = all.stream().filter(hit -> !reach.get(hit.entityId()).within(0.05)).count();
            if (off > 0) {
                wrong.add(i + " all: " + off + " off the plane of " + all.size());
            }
            check(wrong, i + " within", index.planeIntersectWithinDistance(plane, distance), reach, r -> r.within(distance - 1));
            check(wrong, i + " positive", index.planeIntersectPositiveSide(plane), reach, r -> r.low > 1);
            check(wrong, i + " negative", index.planeIntersectNegativeSide(plane), reach, r -> r.high < -1);
        }
        assertEquals(List.of(), wrong.stream().limit(12).toList(),
                     (limited ? "limited: " : "") + wrong.size() + " queries differ");
    }

    /**
     * At tolerance 0 the answer is the points on the plane and the boxes it crosses or touches, however near the plane
     * the others in the same cell are.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void atToleranceZeroOnlyWhatIsOnThePlaneIsReported(Index kind) {
        var index = kind.create();
        var level = (byte) kind.level;
        var on = List.of(point(index, 0, 20_000, level), box(index, 1, 19_900, 20_000, level),
                         box(index, 2, 20_000, 20_100, level), box(index, 3, 19_990, 20_010, level));
        point(index, 4, 20_000.5f, level);
        point(index, 5, 19_999, level);
        box(index, 6, 20_001, 20_100, level);
        box(index, 7, 19_900, 19_999, level);

        var found = index.planeIntersectAll(Plane3D.parallelToYZ(20_000))
                         .stream()
                         .map(PlaneIntersection::entityId)
                         .sorted()
                         .toList();
        assertEquals(on, found);
    }

    private static LongEntityID point(AbstractSpatialIndex<?, LongEntityID, String> index, int i, float x, byte level) {
        var id = new LongEntityID(i);
        index.insert(id, new Point3f(x, 3000 + 10 * i, 3000), level, "point");
        return id;
    }

    private static LongEntityID box(AbstractSpatialIndex<?, LongEntityID, String> index, int i, float from, float to,
                                    byte level) {
        var id = new LongEntityID(i);
        index.insert(id, new Point3f((from + to) / 2, 3000 + 10 * i, 3000), level, "box",
                     new EntityBounds(new Point3f(from, 2995 + 10 * i, 2995), new Point3f(to, 3005 + 10 * i, 3005)));
        return id;
    }

    /** Report the entities of {@code expected} the query left out, and those it reported more than once. */
    private static void check(List<String> wrong, String name,
                              List<PlaneIntersection<LongEntityID, String>> found, Map<LongEntityID, Reach> reach,
                              Predicate<Reach> expected) {
        var reported = found.stream().map(PlaneIntersection::entityId).toList();
        var missed = reach.entrySet()
                          .stream()
                          .filter(e -> expected.test(e.getValue()) && !reported.contains(e.getKey()))
                          .count();
        var twice = reported.size() - reported.stream().distinct().count();
        if (missed + twice > 0) {
            wrong.add(name + ": " + missed + " missed, " + twice + " repeats of " + reported.size());
        }
    }

    private static Reach reach(Plane3D plane, Point3f p, EntityBounds box) {
        if (box == null) {
            var d = distance(plane, p.x, p.y, p.z);
            return new Reach(d, d);
        }
        double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            var d = distance(plane, (corner & 1) != 0 ? box.getMaxX() : box.getMinX(),
                             (corner & 2) != 0 ? box.getMaxY() : box.getMinY(),
                             (corner & 4) != 0 ? box.getMaxZ() : box.getMinZ());
            low = Math.min(low, d);
            high = Math.max(high, d);
        }
        return new Reach(low, high);
    }

    private static double distance(Plane3D plane, double x, double y, double z) {
        return plane.a() * x + plane.b() * y + plane.c() * z + plane.d();
    }
}
