// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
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
import java.util.Collection;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a ray or plane query reads: the nodes near it, and those holding a box that reaches it, not the whole index. Node
 * visits are counted by the nodes the index makes, each of which counts the reads of its entity list, and entity visits by
 * the index's read of each entity's position.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class QueryReachTest {

    /** The entities are in [0, SPAN) along each axis, inside the prism index's world of 65536. */
    private static final float SPAN = 60_000;

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        /**
         * An index, without spanning in the cube indices, that adds to {@code reads} when a node is read and to
         * {@code tried} for each entity a query tries.
         */
        AbstractSpatialIndex<?, LongEntityID, String> create(AtomicInteger reads, AtomicInteger tried) {
            var ids = new SequentialLongIDGenerator();
            var none = new EntitySpanningPolicy();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(reads);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }
                };
                case TETREE -> new Tetree<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(reads);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }
                };
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(reads);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }
                };
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21, none) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(reads);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }
                };
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21) {
                    @Override
                    protected SpatialNodeImpl<LongEntityID> createNode() {
                        return counted(reads);
                    }

                    @Override
                    protected Point3f getCachedEntityPosition(LongEntityID entityId) {
                        tried.incrementAndGet();
                        return super.getCachedEntityPosition(entityId);
                    }
                };
            };
        }

        private static SpatialNodeImpl<LongEntityID> counted(AtomicInteger reads) {
            return new SpatialNodeImpl<>(100) {
                @Override
                public Collection<LongEntityID> getEntityIds() {
                    reads.incrementAndGet();
                    return super.getEntityIds();
                }
            };
        }
    }

    /** A ray and a plane along one edge of a filled cube read a small part of its nodes. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aQueryFarFromMostOfTheIndexReadsFewNodes(Index kind) {
        var reads = new AtomicInteger();
        var tried = new AtomicInteger();
        var index = kind.create(reads, tried);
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
        reads.set(0);
        tried.set(0);
        var hits = index.rayIntersectAll(ray);
        var rayReads = reads.get();
        var rayTried = tried.get();
        // the pyramid index's coarse tetrahedral cells hold many entities each
        var most = entities / (kind == Index.PYRAMID ? 6 : 20);
        assertTrue(rayTried < most, "the ray tried " + rayTried + " of " + entities + " entities");
        assertTrue(hits.stream().anyMatch(h -> h.entityId().equals(reaching)), "the box the ray reaches");
        assertTrue(rayReads < nodes / 10, "the ray read " + rayReads + " of " + nodes + " nodes");

        reads.set(0);
        var first = index.rayIntersectFirst(ray);
        assertTrue(first.isPresent() && reads.get() < nodes / 10, "the first hit read " + reads.get());

        reads.set(0);
        tried.set(0);
        var cut = index.planeIntersectAll(Plane3D.parallelToYZ(100));
        var planeReads = reads.get();
        var planeTried = tried.get();
        assertTrue(planeTried < entities / (kind == Index.PYRAMID ? 2 : 5),
                   "the plane tried " + planeTried + " of " + entities + " entities");
        assertTrue(cut.stream().anyMatch(h -> h.entityId().equals(reaching)), "the box the plane cuts");
        assertTrue(planeReads < nodes / 5, "the plane read " + planeReads + " of " + nodes + " nodes");
    }

    /** A node's union of bounds follows an entity whose box changes where it is. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxGrownInPlaceIsReachedByTheNextQuery(Index kind) {
        var index = kind.create(new AtomicInteger(), new AtomicInteger());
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
}
