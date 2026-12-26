// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a ray or plane query reads: the nodes near it, and those holding a box that reaches it, not the whole index. Node
 * visits are counted by the nodes the index makes, each of which counts the reads of its entity list and of the union of
 * its bounds; entity visits by the index's read of each entity's position; and a ray's box tests by the index's ray
 * hooks.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class QueryReachTest {

    /** The entities are in [0, SPAN) along each axis, inside the prism index's world of 65536. */
    private static final float SPAN = 60_000;

    /** What the queries of an index did. */
    private static final class Counts {
        private final AtomicInteger reads    = new AtomicInteger();
        private final AtomicInteger unions   = new AtomicInteger();
        private final AtomicInteger tried    = new AtomicInteger();
        private final AtomicInteger boxTests = new AtomicInteger();
        private final AtomicInteger unionWork = new AtomicInteger();
        private final List<Object>  tested    = new ArrayList<>(); // the Tetree's cell tests, by node

        private void reset() {
            reads.set(0);
            unions.set(0);
            tried.set(0);
            tested.clear();
            boxTests.set(0);
            unionWork.set(0);
        }
    }

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        /** An index, without spanning in the cube indices, that counts into {@code counts}. */
        AbstractSpatialIndex<?, LongEntityID, String> create(Counts counts) {
            var ids = new SequentialLongIDGenerator();
            var none = new EntitySpanningPolicy();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(counts);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        counts.tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }

                    @Override
                    protected float getRayCellDistance(int x, int y, int z, int size, Ray3D ray) {
                        counts.boxTests.incrementAndGet();
                        return super.getRayCellDistance(x, y, z, size, ray);
                    }
                };
                case TETREE -> new Tetree<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(counts);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        counts.tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }

                    @Override
                    protected float getRayNodeIntersectionDistance(TetreeKey<? extends TetreeKey<?>> node, Ray3D ray) {
                        counts.boxTests.incrementAndGet();
                        counts.tested.add(node);
                        return super.getRayNodeIntersectionDistance(node, ray);
                    }
                };
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(counts);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        counts.tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }

                    @Override
                    protected float getRayNodeIntersectionDistance(MortonKey node, Ray3D ray) {
                        counts.boxTests.incrementAndGet();
                        return super.getRayNodeIntersectionDistance(node, ray);
                    }
                };
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(counts);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        counts.tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }

                    @Override
                    protected float getRayNodeIntersectionDistance(PyramidKey node, Ray3D ray) {
                        counts.boxTests.incrementAndGet();
                        return super.getRayNodeIntersectionDistance(node, ray);
                    }
                };
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(counts);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        counts.tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }

                    @Override
                    protected float getRayNodeIntersectionDistance(PrismKey node, Ray3D ray) {
                        counts.boxTests.incrementAndGet();
                        return super.getRayNodeIntersectionDistance(node, ray);
                    }
                };
            };
        }

        private static SpatialNodeImpl<LongEntityID> counted(Counts counts) {
            return new SpatialNodeImpl<>(100) {
                @Override
                public Collection<LongEntityID> getEntityIds() {
                    counts.reads.incrementAndGet();
                    return super.getEntityIds();
                }

                @Override
                protected void advanceUnionVersion() {
                    counts.unionWork.incrementAndGet();
                    super.advanceUnionVersion();
                }

                @Override
                public EntityBounds boundsUnion(Function<LongEntityID, EntityBounds> boundsOf) {
                    counts.unions.incrementAndGet();
                    return super.boundsUnion(boundsOf);
                }
            };
        }
    }

    /** A ray and a plane along one edge of a filled cube read a small part of its nodes. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aQueryFarFromMostOfTheIndexReadsFewNodes(Index kind) {
        var counts = new Counts();
        var index = kind.create(counts);
        var random = new Random(0x5eed);
        for (int i = 0; i < 4000; i++) {
            var p = new Point3f(random.nextFloat() * SPAN, random.nextFloat() * SPAN, random.nextFloat() * SPAN);
            EntityBounds bounds = null;
            if (i % 10 == 0) {
                var half = 1 + random.nextFloat() * 300;
                bounds = new EntityBounds(new Point3f(Math.max(0, p.x - half), Math.max(0, p.y - half),
                                                      Math.max(0, p.z - half)),
                                          new Point3f(p.x + half, p.y + half, p.z + half));
            }
            index.insert(new LongEntityID(i), p, kind.level, "e" + i, bounds);
        }
        // a box filed far from the ray and the plane, reaching both
        var reaching = new LongEntityID(5000);
        index.insert(reaching, new Point3f(30_000, 30_000, 30_000), kind.level, "reaching",
                     new EntityBounds(new Point3f(50, 50, 50), new Point3f(30_100, 30_100, 30_100)));
        var nodes = index.nodes().count();
        // the pyramid index files its tetrahedral regions in coarser cells, so it has fewer nodes
        assertTrue(nodes > 1000, "nodes: " + nodes);

        var ray = new Ray3D(new Point3f(100, 100, 0), new Vector3f(0, 0, 1));
        var entities = index.entityCount();
        counts.reset();
        var hits = index.rayIntersectAll(ray);
        var rayReads = counts.reads.get();
        var rayTried = counts.tried.get();
        // the pyramid index's coarse tetrahedral cells hold many entities each
        var most = entities / (kind == Index.PYRAMID ? 6 : 20);
        assertTrue(rayTried < most, "the ray tried " + rayTried + " of " + entities + " entities");
        assertTrue(hits.stream().anyMatch(h -> h.entityId().equals(reaching)), "the box the ray reaches");
        assertTrue(rayReads < nodes / 10, "the ray read " + rayReads + " of " + nodes + " nodes");

        counts.reset();
        var first = index.rayIntersectFirst(ray);
        assertTrue(first.isPresent() && counts.reads.get() < nodes / 10, "the first hit read " + counts.reads.get());

        counts.reset();
        var cut = index.planeIntersectAll(Plane3D.parallelToYZ(100));
        var planeReads = counts.reads.get();
        var planeTried = counts.tried.get();
        assertTrue(planeTried < entities / (kind == Index.PYRAMID ? 2 : 5),
                   "the plane tried " + planeTried + " of " + entities + " entities");
        assertTrue(cut.stream().anyMatch(h -> h.entityId().equals(reaching)), "the box the plane cuts");
        assertTrue(planeReads < nodes / 5, "the plane read " + planeReads + " of " + nodes + " nodes");
    }

    /**
     * One pass: a ray tests a node's cell at most once, and with no box in the index it reads no union. With a box in
     * the index a scanning index tests every node and reads every union; the Tetree descends, and reads only the union
     * of the node holding the box.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aRayTestsEachNodeAtMostOnceAndReadsNoUnionWithoutABox(Index kind) {
        var counts = new Counts();
        var index = kind.create(counts);
        var random = new Random(0x10ad);
        for (int i = 0; i < 2000; i++) {
            var p = new Point3f(random.nextFloat() * SPAN, random.nextFloat() * SPAN, random.nextFloat() * SPAN);
            index.insert(new LongEntityID(i), p, kind.level, "e" + i);
        }
        var target = index.getEntityManager().getEntityPosition(new LongEntityID(7));
        var direction = new Vector3f(target.x - 100, target.y - 100, target.z);
        var ray = new Ray3D(new Point3f(100, 100, 0), direction);

        var nodes = (int) index.nodes().count();
        counts.reset();
        assertTrue(index.rayIntersectAll(ray).stream().anyMatch(h -> h.entityId().equals(new LongEntityID(7))));
        assertEquals(0, counts.unions.get(), "unions read without a box");
        assertTrue(counts.boxTests.get() <= nodes || kind == Index.OCTREE,
                   "box tests " + counts.boxTests.get() + " of " + nodes + " nodes");

        index.insert(new LongEntityID(5000), new Point3f(30_000, 30_000, 30_000), kind.level, "box",
                     new EntityBounds(new Point3f(29_000, 29_000, 29_000), new Point3f(31_000, 31_000, 31_000)));
        nodes = (int) index.nodes().count();
        counts.reset();
        index.rayIntersectAll(ray);
        if (kind == Index.TETREE) {
            // it descends: it looks at the nodes the ray meets and at those holding a box, not at the rest
            var tests = counts.boxTests.get();
            assertTrue(tests > 0 && tests < nodes / 10, "cell tests " + tests + " of " + nodes + " nodes");
            assertEquals(1, counts.unions.get(), "the union of the one node holding a box, read once");
            assertEquals(new HashSet<>(counts.tested).size(), counts.tested.size(), "a node tested twice");
            // toward the box, so that the descent meets the node the box already found
            counts.reset();
            index.rayIntersectAll(new Ray3D(new Point3f(100, 100, 0), new Vector3f(29_900, 29_900, 30_000)));
            assertTrue(!counts.tested.isEmpty());
            assertEquals(new HashSet<>(counts.tested).size(), counts.tested.size(), "a node tested twice");
        } else {
            assertEquals(nodes, counts.boxTests.get(), "a box in the index: each node's cell tested once");
            assertEquals(nodes, counts.unions.get(), "and its union read once");
        }
    }

    /**
     * The writes of an index that has never held a box do no work on a node's union, whatever has been queried; with a
     * box in it and a query made, they do.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void writesToAPointsOnlyIndexDoNoUnionWork(Index kind) {
        var counts = new Counts();
        var index = kind.create(counts);
        var random = new Random(0x90);
        var points = new java.util.ArrayList<Point3f>();
        for (int i = 0; i < 1000; i++) {
            points.add(new Point3f(random.nextFloat() * SPAN, random.nextFloat() * SPAN, random.nextFloat() * SPAN));
        }
        for (int i = 0; i < 500; i++) {
            index.insert(new LongEntityID(i), points.get(i), kind.level, "e" + i);
        }
        queryEverything(index, points.get(7));
        for (int i = 0; i < 250; i++) {
            index.removeEntity(new LongEntityID(i));
        }
        for (int i = 500; i < 1000; i++) {
            index.insert(new LongEntityID(i), points.get(i), kind.level, "e" + i);
        }
        assertEquals(0, counts.unions.get(), "unions read");
        assertEquals(0, counts.unionWork.get(), "work done on unions by writes");

        index.insert(new LongEntityID(5000), points.get(7), kind.level, "box",
                     new EntityBounds(points.get(7), 500, 500, 500));
        queryEverything(index, points.get(7));
        counts.reset();
        index.removeEntity(new LongEntityID(999));
        index.removeEntity(new LongEntityID(5000));
        assertTrue(counts.unionWork.get() > 0, "a union that was read is invalidated by a write");
    }

    private static void queryEverything(AbstractSpatialIndex<?, LongEntityID, String> index, Point3f at) {
        var cube = new com.hellblazer.luciferase.lucien.Spatial.Cube(at.x - 100, at.y - 100, at.z - 100, 200);
        index.rayIntersectAll(new Ray3D(new Point3f(100, 100, 0), new Vector3f(at.x - 100, at.y - 100, at.z)));
        index.planeIntersectAll(Plane3D.parallelToYZ(at.x));
        index.entitiesInRegion(cube);
        index.bounding(cube).count();
        index.boundedBy(cube).count();
        index.frustumCullVisible(
        com.hellblazer.luciferase.lucien.Frustum3D.createPerspective(new Point3f(at.x, at.y, at.z + 5000), at,
                                                                     new Vector3f(0, 1, 0), 0.5f, 1, 1, 10_000));
    }

    /** An Octree that holds no box searches from its root cell down, so a ray tests only the cells on its way. */
    @Test
    void aFarRayTestsASmallPartOfAPointsOnlyOctree() {
        var counts = new Counts();
        var index = Index.OCTREE.create(counts);
        var random = new Random(0xfa12);
        for (int i = 0; i < 40_000; i++) {
            var p = new Point3f(random.nextFloat() * SPAN, random.nextFloat() * SPAN, random.nextFloat() * SPAN);
            index.insert(new LongEntityID(i), p, Index.OCTREE.level, "e" + i);
        }
        var target = new LongEntityID(50_000);
        index.insert(target, new Point3f(100, 100, 30_000), Index.OCTREE.level, "on the ray");
        var nodes = index.nodes().count();
        assertTrue(nodes > 15_000, "nodes: " + nodes);

        var ray = new Ray3D(new Point3f(100, 100, 0), new Vector3f(0, 0, 1));
        counts.reset();
        var hits = index.rayIntersectAll(ray);

        assertTrue(hits.stream().anyMatch(h -> h.entityId().equals(target)), "the entity on the ray");
        assertTrue(counts.boxTests.get() > 0 && counts.boxTests.get() < nodes / 20,
                   "box tests " + counts.boxTests.get() + " of " + nodes + " nodes");
        assertTrue(counts.reads.get() < nodes / 100, "nodes read: " + counts.reads.get());
        assertEquals(0, counts.unions.get());
    }

    /** A node's union of bounds follows an entity whose box changes where it is. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxGrownInPlaceIsReachedByTheNextQuery(Index kind) {
        var index = kind.create(new Counts());
        var id = new LongEntityID(1);
        var position = new Point3f(30_000, 30_000, 30_000);
        index.insert(id, position, kind.level, "box",
                     new EntityBounds(new Point3f(29_990, 29_990, 29_990), new Point3f(30_010, 30_010, 30_010)));
        var ray = new Ray3D(new Point3f(100, 100, 0), new Vector3f(0, 0, 1));
        var plane = Plane3D.parallelToYZ(100);
        assertEquals(0, index.rayIntersectAll(ray).size(), "out of the ray's way");
        assertEquals(0, index.planeIntersectAll(plane).size(), "out of the plane's way");

        index.getEntityManager()
             .setEntityBounds(id, new EntityBounds(new Point3f(50, 50, 50), new Point3f(30_010, 30_010, 30_010)));

        assertEquals(1, index.rayIntersectAll(ray).size(), "ray, after the box grew");
        assertEquals(1, index.planeIntersectAll(plane).size(), "plane, after the box grew");
    }

    /** The cull too keeps a node's union, and must follow the box. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxGrownInPlaceIsSeenByTheNextCull(Index kind) {
        var index = kind.create(new Counts());
        var id = new LongEntityID(1);
        var position = new Point3f(30_000, 30_000, 30_000);
        var small = new EntityBounds(new Point3f(29_990, 29_990, 29_990), new Point3f(30_010, 30_010, 30_010));
        index.insert(id, position, kind.level, "box", small);
        var eye = new Point3f(100, 100, 1);
        var frustum = Frustum3D.createPerspective(eye, new Point3f(100, 100, 1_000), new Vector3f(0, 1, 0), 0.01f, 1f,
                                                  1f, 60_000f);
        assertEquals(0, index.frustumCullVisible(frustum, eye).size(), "out of view");
        assertEquals(0, index.frustumCullVisible(frustum).size(), "out of view, ids");

        index.getEntityManager()
             .setEntityBounds(id, new EntityBounds(new Point3f(50, 50, 50), new Point3f(30_010, 30_010, 30_010)));

        assertEquals(1, index.frustumCullVisible(frustum, eye).size(), "after the box grew");
        assertEquals(1, index.frustumCullVisible(frustum).size(), "ids, after the box grew");

        index.getEntityManager().setEntityBounds(id, small);

        assertEquals(0, index.frustumCullVisible(frustum, eye).size(), "after it shrank");
        assertEquals(0, index.frustumCullVisible(frustum).size(), "ids, after it shrank");
    }
}
