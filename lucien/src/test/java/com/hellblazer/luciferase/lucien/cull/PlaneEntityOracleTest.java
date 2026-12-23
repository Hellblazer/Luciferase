// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.cull;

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
        var random = new Random(0x5eed);
        var index = kind.create();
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
            index.insert(id, p, (byte) (kind.level + random.nextInt(3)), "e" + i, bounds);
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
            check(wrong, i + " all", index.planeIntersectAll(plane), reach, r -> r.low < -1 && r.high > 1);
            check(wrong, i + " within", index.planeIntersectWithinDistance(plane, distance), reach, r -> r.within(distance - 1));
            check(wrong, i + " positive", index.planeIntersectPositiveSide(plane), reach, r -> r.low > 1);
            check(wrong, i + " negative", index.planeIntersectNegativeSide(plane), reach, r -> r.high < -1);
        }
        assertEquals(List.of(), wrong.stream().limit(12).toList(), wrong.size() + " queries differ");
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
