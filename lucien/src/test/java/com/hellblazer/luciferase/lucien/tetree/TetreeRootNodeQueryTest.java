// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The level 0 node holds entities anywhere in the root cube, of all six root trees. Every query must reach it as that
 * cube. The oracle is the entity positions: each query is aimed at one of them.
 *
 * @author hal.hildebrand
 */
class TetreeRootNodeQueryTest {

    private static final int ENTITIES = 200;

    @Test
    void aRegionQueryReachesEveryEntityOfTheRootNode() {
        var fixture = rootNodeTree();
        var missed = new ArrayList<Point3f>();
        fixture.entities.forEach((id, p) -> {
            var box = new Spatial.Cube(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, 1);
            if (!fixture.tree.entitiesInRegion(box).contains(id) || fixture.tree.bounding(box).noneMatch(
            node -> node.entityIds().contains(id))) {
                missed.add(p);
            }
        });
        assertEquals(List.of(), missed, () -> missed.size() + " of " + ENTITIES + " missed");
    }

    @Test
    void aRayReachesEveryEntityOfTheRootNode() {
        var fixture = rootNodeTree();
        var missed = new ArrayList<Point3f>();
        fixture.entities.forEach((id, p) -> {
            var ray = new Ray3D(new Point3f(p.x, p.y, 0.25f), new Vector3f(0, 0, 1));
            var all = fixture.tree.rayIntersectAll(ray).stream().anyMatch(hit -> hit.entityId().equals(id));
            var within = fixture.tree.rayIntersectWithin(ray, 2000).stream()
                                     .anyMatch(hit -> hit.entityId().equals(id));
            if (!all || !within) {
                missed.add(p);
            }
        });
        assertEquals(List.of(), missed, () -> missed.size() + " of " + ENTITIES + " missed");
    }

    /** The nearest hit is the nearest one whether it is filed in the root node or in a fine node. */
    @Test
    void theFirstRayHitIsTheNearestAcrossTheRootNodeAndFineNodes() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 21);
        var random = new Random(31);
        var wrong = new ArrayList<String>();
        var rootHits = 0;
        var fineHits = 0;
        var lanes = new LinkedHashMap<Point3f, LongEntityID>();
        for (int i = 0; i < 40; i++) {
            // three entities on a ray of their own along +z: one in the root node and two in fine nodes, so that a
            // fine node entered beyond the best hit stands between the search and the root node if it is out of order
            float x = 40 + 20 * i, y = 40 + random.nextFloat() * 900;
            var rootZ = 100 + random.nextFloat() * 800;
            var fineZ = 100 + random.nextFloat() * 800;
            var inRoot = tree.insert(new Point3f(x, y, rootZ), (byte) 0, "root");
            var fine = tree.insert(new Point3f(x, y, fineZ), (byte) 18, "fine");
            tree.insert(new Point3f(x, y, fineZ + 50), (byte) 18, "beyond");
            var nearest = rootZ < fineZ ? inRoot : fine;
            if (nearest.equals(inRoot)) {
                rootHits++;
            } else {
                fineHits++;
            }
            lanes.put(new Point3f(x, y, 1), nearest);
        }
        assertTrue(rootHits > 5 && fineHits > 5, "both kinds of nearest hit: " + rootHits + ", " + fineHits);
        lanes.forEach((origin, nearest) -> {
            var first = tree.rayIntersectFirst(new Ray3D(origin, new Vector3f(0, 0, 1)));
            if (first.isEmpty() || !first.get().entityId().equals(nearest)) {
                wrong.add(origin + " expected " + nearest + " got " + first.map(h -> h.entityId().toString()));
            }
        });
        assertEquals(List.of(), wrong, () -> wrong.size() + " wrong");
    }

    @Test
    void aPlaneFrustumAndNearestNeighbourSearchReachEveryEntityOfTheRootNode() {
        var fixture = rootNodeTree();
        var random = new Random(41);
        var missedPlane = new ArrayList<Point3f>();
        var missedFrustum = new ArrayList<Point3f>();
        var missedNearest = new ArrayList<Point3f>();
        fixture.entities.forEach((id, p) -> {
            // for a point outside the type 0 tetrahedron (x >= z >= y), a plane parallel to the face that separates
            // them, which therefore misses that tetrahedron
            var normal = p.x < p.z ? new Vector3f(1, 0, -1) : p.z < p.y ? new Vector3f(0, -1, 1) : new Vector3f(
            random.nextFloat() + 0.1f, random.nextFloat() + 0.1f, random.nextFloat() + 0.1f);
            normal.normalize();
            if (fixture.tree.planeIntersectAll(Plane3D.fromPointAndNormal(p, normal), 0.5f).stream()
                            .noneMatch(hit -> hit.entityId().equals(id))) {
                missedPlane.add(p);
            }
            var camera = new Point3f(p.x, p.y, p.z + 5000);
            var frustum = Frustum3D.createPerspective(camera, p, new Vector3f(0, 1, 0), (float) Math.toRadians(10), 1,
                                                      10, 20_000);
            if (!fixture.tree.frustumCullVisible(frustum).contains(id)) {
                missedFrustum.add(p);
            }
            if (!fixture.tree.kNearestNeighbors(p, 1, 5).equals(List.of(id))) {
                missedNearest.add(p);
            }
        });
        assertEquals(List.of(), missedPlane, () -> "planes missed " + missedPlane.size());
        assertEquals(List.of(), missedFrustum, () -> "frustums missed " + missedFrustum.size());
        assertEquals(List.of(), missedNearest, () -> "nearest neighbours missed " + missedNearest.size());
    }

    /** The root node is inside a volume only when the whole root cube is. */
    @Test
    void theRootNodeIsBoundedOnlyByAVolumeHoldingTheRootCube() {
        var fixture = rootNodeTree();
        float cube = Constants.lengthAtLevel((byte) 0);

        assertEquals(1, fixture.tree.boundedBy(new Spatial.Cube(0, 0, 0, cube)).count());
        assertEquals(0, fixture.tree.boundedBy(new Spatial.Cube(0, 0, 0, cube / 2)).count());
        assertEquals(0, fixture.tree.boundedBy(new Spatial.Sphere(cube, cube, cube, cube)).count(),
                     "a sphere whose box holds the root cube but which leaves out a corner of it");
        assertEquals(1, fixture.tree.bounding(new Spatial.Cube(0, cube / 2, 0, 10)).count(),
                     "a box outside the type 0 tetrahedron is still in the root cube");
    }

    @Test
    void theTetrahedralQueryBoundAndTheRangeVisitorReachTheRootNode() {
        var fixture = rootNodeTree();
        var missed = new ArrayList<Point3f>();
        fixture.entities.forEach((id, p) -> {
            var box = new Spatial.aabt.Box(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, p.x + 0.5f, p.y + 0.5f, p.z + 0.5f);
            var filtered = fixture.tree.boundingFiltered(box).anyMatch(node -> node.entityIds().contains(id));
            var visitor = new RangeQueryVisitor<LongEntityID, String>(
            new VolumeBounds(box.originX(), box.originY(), box.originZ(), box.extentX(), box.extentY(),
                             box.extentZ()), true);
            fixture.tree.traverse(visitor, com.hellblazer.luciferase.lucien.visitor.TraversalStrategy.DEPTH_FIRST);
            var visited = visitor.getResults().stream().anyMatch(node -> node.entityIds().contains(id));
            if (!filtered || !visited) {
                missed.add(p);
            }
        });
        assertEquals(List.of(), missed, () -> missed.size() + " of " + ENTITIES + " missed");
    }

    /** Two level 1 nodes of tree 3 merge into the root node, which is outside the type 0 tetrahedron. */
    @Test
    void entitiesMergedIntoTheRootNodeStayInRange() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 10);
        var cells = List.of(Tet.rootTetrahedron((byte) 3).child(0), Tet.rootTetrahedron((byte) 3).child(1));
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (var cell : cells) {
            var v = cell.coordinates();
            var centroid = new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f,
                                       (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                                       (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
            entities.put(tree.insert(centroid, (byte) 1, "e"), centroid);
        }
        TreeBalancer<TetreeKey<? extends TetreeKey<?>>, LongEntityID> balancer = tree.createTreeBalancer();

        balancer.rebalanceSubtree(cells.getFirst().tmIndex());

        var rootKey = new Tet(0, 0, 0, (byte) 0, (byte) 0).tmIndex();
        entities.forEach((id, p) -> {
            assertEquals(Set.of(rootKey), Set.copyOf(tree.getEntityManager().getEntityLocations(id)), "merged");
            assertTrue(tree.entitiesInRegion(new Spatial.Cube(p.x - 1, p.y - 1, p.z - 1, 2)).contains(id),
                       "in range at " + p);
        });
    }

    /** Over 5000 nodes the range scan takes its other branch. */
    @Test
    void aRegionQueryReachesTheRootNodeOfALargeTree() {
        var fixture = rootNodeTree();
        var random = new Random(37);
        float cube = Constants.lengthAtLevel((byte) 0);
        for (int i = 0; i < 6000; i++) {
            fixture.tree.insert(new Point3f(random.nextFloat() * cube / 2, random.nextFloat() * cube / 2,
                                            random.nextFloat() * cube / 2), (byte) 10, "fine");
        }
        assertTrue(fixture.tree.getSortedSpatialIndices().size() > 5000, "enough nodes for the other branch");
        var missed = new ArrayList<Point3f>();
        fixture.entities.forEach((id, p) -> {
            if (!fixture.tree.entitiesInRegion(new Spatial.Cube(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, 1)).contains(id)) {
                missed.add(p);
            }
        });
        assertEquals(List.of(), missed, () -> missed.size() + " of " + ENTITIES + " missed");
    }

    private record Fixture(Tetree<LongEntityID, String> tree, Map<LongEntityID, Point3f> entities) {
    }

    /** Entities filed in the level 0 node, at seeded points that fall in all six root trees. */
    private static Fixture rootNodeTree() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 1000, (byte) 10);
        var random = new Random(29);
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (int i = 0; i < ENTITIES; i++) {
            var p = new Point3f(1 + random.nextFloat() * 999, 1 + random.nextFloat() * 999,
                                1 + random.nextFloat() * 999);
            entities.put(tree.insert(p, (byte) 0, "e"), p);
        }
        assertEquals(1, tree.getSortedSpatialIndices().size(), "one node, at level 0");
        return new Fixture(tree, entities);
    }

    /**
     * A split of the level 0 node on insertion is into the cells of all six root trees: its entities move to level 1
     * cells or finer that hold their positions, and the walk from the root reaches every node. One entity may be on the
     * level 0 node: the insert after the split finds it empty, and an empty node takes an entity whether or not it has
     * children, on every index.
     */
    @Test
    void anInsertThatSplitsTheRootNodeSpreadsItOverAllSixRootTrees() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        var random = new Random(37);
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (int i = 0; i < 400; i++) {
            var p = new Point3f(1 + random.nextFloat() * Constants.MAX_COORD / 2,
                                1 + random.nextFloat() * Constants.MAX_COORD / 2,
                                1 + random.nextFloat() * Constants.MAX_COORD / 2);
            entities.put(tree.insert(p, (byte) 0, "e"), p);
        }

        var misfiled = new ArrayList<Point3f>();
        var rootTrees = new java.util.TreeSet<Byte>();
        var onRoot = new ArrayList<Point3f>();
        entities.forEach((id, p) -> {
            for (var key : tree.getEntityLocations(id)) {
                var cell = Tet.tetrahedron(key);
                if (cell.l() == 0) {
                    onRoot.add(p);
                } else if (!cell.contains(p)) {
                    misfiled.add(p);
                } else {
                    var ancestor = cell;
                    while (ancestor.l() > 1) {
                        ancestor = ancestor.parent();
                    }
                    rootTrees.add(ancestor.familyParent().type());
                }
            }
        });
        assertTrue(onRoot.size() <= 1, () -> onRoot.size() + " entities stayed on the level 0 node");
        assertEquals(List.of(), misfiled, () -> misfiled.size() + " entities not in a cell that holds them");
        assertEquals(6, rootTrees.size(), "root trees: " + rootTrees);

        var walked = 0;
        var walk = tree.parentChildIterator(Tet.tetrahedron(tree.getSortedSpatialIndices().first()).tmIndex());
        while (walk.hasNext()) {
            walk.next();
            walked++;
        }
        assertEquals(tree.getSortedSpatialIndices().size(), walked, "the walk from the root reaches every node");
    }

    /**
     * Two entities of the level 0 node within the collision distance of one another, far from the type 0 tetrahedron.
     * The level 0 node has no other node in its cell to look in.
     */
    @Test
    void allCollisionsAreFoundBetweenEntitiesOfTheRootNode() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 21);
        var a = tree.insert(new Point3f(100, 900, 500), (byte) 0, "a");
        var b = tree.insert(new Point3f(100.03f, 900, 500), (byte) 0, "b");
        tree.insert(new Point3f(700, 100, 300), (byte) 0, "far");

        var pairs = tree.findAllCollisions();

        assertEquals(1, pairs.size(), "one pair: " + pairs);
        assertEquals(Set.of(a, b), Set.of(pairs.getFirst().entityId1(), pairs.getFirst().entityId2()));
    }
}
