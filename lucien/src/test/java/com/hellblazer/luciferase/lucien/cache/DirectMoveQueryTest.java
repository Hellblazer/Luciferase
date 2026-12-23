package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.PlaneIntersection;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex.CollisionPair;
import com.hellblazer.luciferase.lucien.SpatialIndex.RayIntersection;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Id;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Kind;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A position written through {@code getEntityManager()} leaves the entity in its old nodes. Every query that reads
 * positions answers for the new one.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class DirectMoveQueryTest {

    @BeforeAll
    static void failOnABrokenRangeInsteadOfScanning() {
        KnnSearcher.propagateRangeFailures = true;
    }

    @AfterAll
    static void scanOnABrokenRange() {
        KnnSearcher.propagateRangeFailures = false;
    }

    private static Point3f random(Random random) {
        return new Point3f(1000 + random.nextInt(400_000), 1000 + random.nextInt(400_000),
                           1000 + random.nextInt(400_000));
    }

    private static byte level(Random random) {
        return (byte) (6 + random.nextInt(9));
    }

    private static <T> Set<T> set(List<T> list) {
        return list.stream().collect(Collectors.toSet());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void positionQueriesMatchBruteForceUnderDirectMoves(Kind kind) {
        for (int seed = 0; seed < 4; seed++) {
            var random = new Random(0xd1 + seed);
            var index = kind.create();
            var positions = new LinkedHashMap<Id, Point3f>();
            for (int i = 0; i < 120; i++) {
                var id = new Id(i);
                var p = random(random);
                index.insert(id, p, level(random), "e");
                positions.put(id, p);
            }
            var movedFrom = new LinkedHashMap<Id, Point3f>();
            for (int i = 0; i < 45; i++) {
                var id = new Id(random.nextInt(120));
                var operation = random.nextInt(3);
                if (operation == 2) {
                    rewriteInPlace(index, id, positions);
                    continue;
                }
                var p = random(random);
                movedFrom.putIfAbsent(id, positions.get(id));
                if (operation == 0) {
                    index.getEntityManager().updateEntityPosition(id, p);
                } else {
                    index.getEntityManager().createOrUpdateEntity(id, "rewritten", p, null);
                }
                positions.put(id, p);
            }
            // a rewrite where the entity is must leave a moved one as findable as it was
            new ArrayList<>(movedFrom.keySet()).stream()
                                               .filter(id -> random.nextBoolean())
                                               .forEach(id -> rewriteInPlace(index, id, positions));
            check(kind, index, positions, movedFrom, random, "seed " + seed + " after direct moves");

            // the index goes on working: it files some moved entities again, and takes new ones into the old nodes
            var again = new ArrayList<>(movedFrom.keySet()).subList(0, movedFrom.size() / 2);
            for (var id : again) {
                var p = random(random);
                index.updateEntity(id, p, level(random));
                positions.put(id, p);
            }
            for (int i = 120; i < 160; i++) {
                var id = new Id(i);
                var p = random(random);
                index.insert(id, p, level(random), "e");
                positions.put(id, p);
            }
            check(kind, index, positions, movedFrom, random, "seed " + seed + " after index moves and inserts");
        }
    }

    private static void rewriteInPlace(AbstractSpatialIndex<?, Id, String> index, Id id, Map<Id, Point3f> positions) {
        index.getEntityManager().createOrUpdateEntity(id, "rewritten", positions.get(id), null);
    }

    private void check(Kind kind, AbstractSpatialIndex<?, Id, String> index, Map<Id, Point3f> positions,
                       Map<Id, Point3f> movedFrom, Random random, String when) {
        var points = new ArrayList<Point3f>();
        movedFrom.forEach((id, old) -> {
            points.add(old);
            points.add(positions.get(id));
        });
        for (int i = 0; i < 20; i++) {
            points.add(random(random));
        }

        for (var point : points) {
            for (var maxDistance : new float[] { 5, 60_000, Float.MAX_VALUE }) {
                var k = 1 + random.nextInt(5);
                assertEquals(KnnCellBoundTest.bruteForce(positions, point, k, maxDistance),
                             index.kNearestNeighbors(point, k, maxDistance),
                             when + ": k-NN " + point + " k=" + k + " within " + maxDistance);
            }

            var extent = 1 + random.nextInt(random.nextBoolean() ? 100 : 100_000);
            var cube = new Spatial.Cube(Math.max(0, point.x - extent / 2f), Math.max(0, point.y - extent / 2f),
                                        Math.max(0, point.z - extent / 2f), extent);
            var inside = positions.entrySet().stream().filter(e -> {
                var p = e.getValue();
                return p.x >= cube.originX() && p.x <= cube.originX() + extent && p.y >= cube.originY()
                && p.y <= cube.originY() + extent && p.z >= cube.originZ() && p.z <= cube.originZ() + extent;
            }).map(Map.Entry::getKey).collect(Collectors.toSet());
            assertEquals(inside, set(index.entitiesInRegion(cube)), when + ": range " + cube);
            if (index instanceof SFCArrayIndex<?, ?>) {
                @SuppressWarnings("unchecked")
                var sfc = (SFCArrayIndex<Id, String>) index;
                var bounds = new VolumeBounds(cube.originX(), cube.originY(), cube.originZ(), cube.originX() + extent,
                                              cube.originY() + extent, cube.originZ() + extent);
                // the SFC range query takes one level; a moved entity has to come back whatever level it was filed at
                var found = set(sfc.entitiesInRegionSFC(bounds, (byte) 10));
                assertTrue(inside.containsAll(found), when + ": SFC range returned outsiders " + cube);
                var movedInside = inside.stream()
                                        .filter(index.getEntityManager().entitiesAwayFromNodes()::contains)
                                        .toList();
                assertTrue(found.containsAll(movedInside), when + ": SFC range missed a moved entity " + cube);
            }
        }

        checkFrustum(kind, index, positions, when);

        var away = index.getEntityManager().entitiesAwayFromNodes();
        for (var id : movedFrom.keySet()) {
            // The Prism and Pyramid node walks of a ray miss entities that no direct write has touched: only the moved
            // ones are asserted there
            if (away.contains(id) || (kind != Kind.PRISM && kind != Kind.PYRAMID)) {
                checkRay(index, id, positions.get(id), movedFrom.get(id), when);
            }
        }
    }

    private void checkFrustum(Kind kind, AbstractSpatialIndex<?, Id, String> index, Map<Id, Point3f> positions,
                              String when) {
        var eye = new Point3f(100_000, 100_000, 0);
        var frustum = Frustum3D.createOrthographic(eye, new Point3f(100_000, 100_000, 400_000), new Vector3f(0, 1, 0),
                                                   0, 90_000, 0, 90_000, 1, 500_000);
        var inside = positions.entrySet()
                              .stream()
                              .filter(e -> frustum.containsPoint(e.getValue()))
                              .map(Map.Entry::getKey)
                              .collect(Collectors.toSet());
        assertTrue(inside.size() > 3, "the frustum holds too few entities to show anything: " + inside.size());
        var ids = set(index.frustumCullVisible(frustum));
        var intersections = index.frustumCullVisible(frustum, eye)
                                 .stream()
                                 .map(FrustumIntersection::entityId)
                                 .collect(Collectors.toSet());
        if (kind == Kind.PYRAMID) {
            // its node test misses cells that are in view, for entities no direct write has touched too
            var moved = index.getEntityManager().entitiesAwayFromNodes();
            var movedInside = inside.stream().filter(moved::contains).toList();
            assertTrue(ids.containsAll(movedInside) && inside.containsAll(ids), when + ": frustum ids");
            assertTrue(intersections.containsAll(movedInside) && inside.containsAll(intersections),
                       when + ": frustum intersections");
        } else {
            assertEquals(inside, ids, when + ": frustum ids");
            assertEquals(inside, intersections, when + ": frustum intersections");
        }
    }

    private void checkRay(AbstractSpatialIndex<?, Id, String> index, Id id, Point3f now, Point3f before, String when) {
        var down = new Vector3f(0, 0, 1);
        var at = new Ray3D(new Point3f(now.x, now.y, now.z - 50), down, 100);
        assertTrue(index.rayIntersectAll(at).stream().map(RayIntersection::entityId).anyMatch(id::equals),
                   when + ": ray through the new position of " + id);
        assertEquals(id, index.rayIntersectFirst(at).orElseThrow().entityId(), when + ": first hit at " + now);
        assertTrue(index.rayIntersectWithin(at, 100).stream().map(RayIntersection::entityId).anyMatch(id::equals),
                   when + ": ray within, " + id);
        if (before.distance(now) > 1000) {
            var old = new Ray3D(new Point3f(before.x, before.y, before.z - 50), down, 100);
            assertTrue(index.rayIntersectAll(old).stream().map(RayIntersection::entityId).noneMatch(id::equals),
                       when + ": ray through the old position of " + id);
        }
    }

    /** A plane query walks the nodes that meet the plane; a moved entity is tested where it is now. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY", "PYRAMID" })
    void aPlaneQueryFindsAMovedEntityOnThePlane(Kind kind) {
        var index = kind.create();
        index.insert(new Id(1), new Point3f(1000, 1000, 1000), (byte) 12, "moved");
        index.getEntityManager().updateEntityPosition(new Id(1), new Point3f(300_000, 300_000, 300_000));

        assertEquals(List.of(new Id(1)), planeHits(index, Plane3D.parallelToXY(300_000)), "the new position");
        assertEquals(List.of(), planeHits(index, Plane3D.parallelToXY(1000)), "the old position");
    }

    private static List<Id> planeHits(AbstractSpatialIndex<?, Id, String> index, Plane3D plane) {
        return index.planeIntersectWithinDistance(plane, 0.5f)
                    .stream()
                    .map(PlaneIntersection::entityId)
                    .distinct()
                    .toList();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void collisionQueriesFollowADirectMove(Kind kind) {
        var index = kind.create();
        var here = new Point3f(5000, 5000, 5000);
        var there = new Point3f(300_000, 300_000, 300_000);
        var arriving = new Id(1);
        var resident = new Id(2);
        var leaving = new Id(3);
        var left = new Id(4);
        index.insert(arriving, new Point3f(200_000, 1000, 1000), (byte) 12, "arriving");
        index.insert(resident, here, (byte) 12, "resident");
        index.insert(leaving, there, (byte) 12, "leaving");
        index.insert(left, there, (byte) 12, "left");
        index.getEntityManager().updateEntityPosition(arriving, here);
        index.getEntityManager().updateEntityPosition(leaving, new Point3f(350_000, 1000, 1000));

        var expected = Set.of(Set.of(arriving, resident));
        assertEquals(expected, pairs(index.findAllCollisions()), "all");
        assertEquals(expected, pairs(index.findCollisions(arriving)), "of the moved one");
        assertEquals(expected, pairs(index.findCollisions(resident)), "of the one it moved to");
        assertEquals(expected, pairs(index.findCollisionsFineGrained(arriving)), "fine grained");
        assertEquals(expected, pairs(index.findCollisionsFineGrained(resident)), "fine grained, the other");
        assertEquals(expected, pairs(index.findCollisionsInRegion(new Spatial.Cube(4000, 4000, 4000, 2000))), "region");
        assertEquals(Set.of(), pairs(index.findCollisions(left)), "of the one left behind");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aPairOfMovedEntitiesIsReportedOnce(Kind kind) {
        var index = kind.create();
        var meet = new Point3f(5000, 5000, 5000);
        for (int i = 1; i <= 3; i++) {
            index.insert(new Id(i), new Point3f(100_000 * i, 1000, 1000), (byte) 12, "e");
        }
        for (int i = 1; i <= 3; i++) {
            index.getEntityManager().updateEntityPosition(new Id(i), meet);
        }

        assertEquals(3, index.findAllCollisions().size(), "one for each pair of the three");
    }

    private static Set<Set<Id>> pairs(List<CollisionPair<Id, String>> collisions) {
        return collisions.stream().map(c -> Set.of(c.entityId1(), c.entityId2())).collect(Collectors.toSet());
    }

    /** Writing another position over an entity the index holds is a direct move too. */
    @Test
    void aDirectRewriteOfAnEntityIsAMove() {
        var index = Kind.OCTREE.create();
        var first = new Point3f(1000, 1000, 1000);
        var second = new Point3f(900_000, 900_000, 900_000);
        index.insert(new Id(1), first, (byte) 12, "e");

        index.getEntityManager().createOrUpdateEntity(new Id(1), "e", second, null);

        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(second, 1, 5));
        assertEquals(List.of(new Id(1)), index.entitiesInRegion(new Spatial.Cube(899_000, 899_000, 899_000, 2000)));

        index.getEntityManager().createOrUpdateEntity(new Id(1), "new content", second, null);

        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(second, 1, 5), "after the rewrite in place");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRewriteInPlaceLeavesAMovedEntityFindable(Kind kind) {
        var index = kind.create();
        var there = new Point3f(900_000, 900_000, 900_000);
        index.insert(new Id(1), new Point3f(1000, 1000, 1000), (byte) 12, "e");
        index.getEntityManager().updateEntityPosition(new Id(1), there);

        index.getEntityManager().createOrUpdateEntity(new Id(1), "new content", there, null);

        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(there, 1, 5));
        assertEquals(Set.of(new Id(1)), index.getEntityManager().entitiesAwayFromNodes());
    }

    /** A spanning entity is stored by its bounds; one positioned outside them is away from its cells from the start. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY" })
    void aRewriteInPlaceLeavesASpanningEntityFindable(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var bounds = new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(1100, 1100, 1100));
        var position = new Point3f(9000, 9000, 9000);
        index.insert(new Id(1), position, (byte) 15, "outside its bounds", bounds);
        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(position, 1, 10));

        index.getEntityManager().createOrUpdateEntity(new Id(1), "new content", position, null);

        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(position, 1, 10), "after the rewrite in place");
    }

    /** A plane query must report a moved entity once, though it is still in a node on the plane. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY", "PYRAMID" })
    void aPlaneQueryReportsAMovedEntityOnce(Kind kind) {
        var index = kind.create();
        index.insert(new Id(1), new Point3f(1000, 1000, 300_000), (byte) 12, "moved within the plane");
        index.getEntityManager().updateEntityPosition(new Id(1), new Point3f(1001, 1001, 300_000));

        var hits = index.planeIntersectWithinDistance(Plane3D.parallelToXY(300_000), 0.5f);

        assertEquals(List.of(new Id(1)), hits.stream().map(PlaneIntersection::entityId).toList());
    }

    /** The tet-shaped region query of the Tetree takes its candidates from nodes, and the moved entities besides. */
    @Test
    void aTetShapedRegionQueryFindsAMovedCollision() {
        var index = (Tetree<Id, String>) (AbstractSpatialIndex<?, Id, String>) Kind.TETREE.create();
        var region = new Tet(0, 0, 0, (byte) 3, (byte) 0);
        var here = centroid(region);
        index.insert(new Id(1), new Point3f(1_500_000, 1_500_000, 1_500_000), (byte) 12, "arriving");
        index.insert(new Id(2), here, (byte) 12, "resident");

        index.getEntityManager().updateEntityPosition(new Id(1), here);

        assertEquals(Set.of(Set.of(new Id(1), new Id(2))), pairs(index.findCollisionsInRegion(region)));
    }

    private static Point3f centroid(Tet tet) {
        var vertices = tet.coordinates();
        var sum = new Point3f();
        for (var vertex : vertices) {
            sum.x += vertex.x / 4f;
            sum.y += vertex.y / 4f;
            sum.z += vertex.z / 4f;
        }
        return sum;
    }

    @Test
    void anIndexMoveEndsTheSpecialTreatment() {
        var index = Kind.OCTREE.create();
        index.insert(new Id(1), new Point3f(1000, 1000, 1000), (byte) 12, "e");
        index.getEntityManager().updateEntityPosition(new Id(1), new Point3f(9000, 9000, 9000));
        assertEquals(Set.of(new Id(1)), index.getEntityManager().entitiesAwayFromNodes());

        index.updateEntity(new Id(1), new Point3f(50_000, 50_000, 50_000), (byte) 12);

        assertEquals(Set.of(), index.getEntityManager().entitiesAwayFromNodes());
    }
}
