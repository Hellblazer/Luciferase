// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeBalancer;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeBalancer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Queries on an index whose entities are held at more than one level: after a split, after a merge, after an insert at
 * another level. Collisions and lookups must not depend on the level a node is at, and removal must leave no empty
 * split node behind.
 */
class AcrossLevelsTest {

    private static final byte LEVEL    = 12; // cells 512 wide
    private static final int  CAPACITY = 4;
    private static final byte DEPTH    = 21;

    enum Kind {
        OCTREE, TETREE, SFC_ARRAY, PRISM, PYRAMID;

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var generator = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(generator, CAPACITY, DEPTH);
                case TETREE -> new Tetree<LongEntityID, String>(generator, CAPACITY, DEPTH);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(generator);
                case PRISM -> new Prism<LongEntityID, String>(generator, 2097152f, 21);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(generator);
            };
        }
    }

    private static Point3f p(float x, float y, float z) {
        return new Point3f(x, y, z);
    }

    /** Two points 0.05 apart on the two sides of x = 512, and then enough entities beside one to split its cell. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aPairAcrossASplitCellBoundaryCollides(Kind kind) {
        var index = kind.create();
        var a = index.insert(p(511.975f, 100, 100), LEVEL, "a");
        var b = index.insert(p(512.025f, 100, 100), LEVEL, "b");
        var random = new Random(5);
        for (int i = 0; i < 12; i++) {
            index.insert(p(520 + random.nextFloat() * 400, 20 + random.nextFloat() * 400,
                           20 + random.nextFloat() * 400), LEVEL, "more");
        }

        assertCollide(index, a, b);
    }

    /** A merge moves entities up a level; later inserts at the same places land below them. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE" })
    void aMergedEntityCollidesWithALaterOneAndIsStillLookedUp(Kind kind) {
        var index = kind.create();
        var at = p(100, 60, 80);
        var first = index.insert(at, LEVEL, "first");
        var key = index.calculateSpatialIndex(at, LEVEL);
        assertTrue(balancer(kind, index).mergeNodes(cast(Set.of(key)), cast(key.parent())), "precondition: merged");

        assertTrue(index.lookup(at, LEVEL).contains(first), "lookup at the level the entity was inserted at");

        var second = index.insert(at, LEVEL, "second");
        assertCollide(index, first, second);
        assertTrue(index.lookup(at, LEVEL).containsAll(List.of(first, second)));
        var elsewhere = p(900, 900, 900);
        assertTrue(index.lookup(elsewhere, LEVEL).isEmpty(), "the merged entity is in no other cell");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void collisionsAcrossLevelsAgreeWithEveryPair(Kind kind) {
        var balanced = kind == Kind.OCTREE || kind == Kind.TETREE;
        for (var seed = 0; seed < 6; seed++) {
            var random = new Random(seed);
            var index = kind.create();
            var bounded = seed % 2 == 1;
            var levels = new HashMap<LongEntityID, Byte>();
            var next = 0;
            for (var step = 0; step < 220; step++) {
                var choice = random.nextInt(20);
                var ids = new ArrayList<>(levels.keySet());
                ids.sort(null);
                if (choice < 12 || ids.isEmpty()) {
                    var id = new LongEntityID(next++);
                    var at = clustered(random);
                    var level = (byte) (random.nextInt(8) == 0 ? LEVEL - 1 + random.nextInt(3) : LEVEL);
                    index.insert(id, at, level, "e", bounded && random.nextInt(6) == 0 ? box(at, random) : null);
                    levels.put(id, level);
                } else if (choice < 15) {
                    var id = ids.get(random.nextInt(ids.size()));
                    index.removeEntity(id);
                    levels.remove(id);
                } else if (choice < 17) {
                    var id = ids.get(random.nextInt(ids.size()));
                    if (index.getEntityBounds(id) == null) {
                        index.updateEntity(id, clustered(random), levels.get(id));
                    }
                } else if (balanced) {
                    merge(kind, index, random);
                }
                if (step % 20 == 19) {
                    assertQueriesMatchEveryPair(index, levels, kind + " seed " + seed + " step " + step);
                }
            }
        }
    }

    /** A trim removes nothing a lookup needs, in any index, split or not. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTrimLosesNothing(Kind kind) {
        var index = kind.create();
        var random = new Random(3);
        var positions = new HashMap<LongEntityID, Point3f>();
        for (int i = 0; i < 40; i++) {
            var at = p(520 + random.nextFloat() * 400, 520 + random.nextFloat() * 400,
                       520 + random.nextFloat() * 400);
            positions.put(index.insert(at, LEVEL, "e"), at);
        }

        index.trimEmptyNodes();
        var later = p(700, 700, 700);
        positions.put(index.insert(later, LEVEL, "after the trim"), later);

        positions.forEach((id, at) -> assertTrue(index.lookup(at, LEVEL).contains(id), "lost " + id + " at " + at));
    }

    /** Entities that move about leave no empty split node behind, and the last removal leaves an empty index. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE" })
    void movingEntitiesLeaveNoEmptySplitNodes(Kind kind) {
        var index = kind.create();
        var random = new Random(9);
        var positions = new HashMap<LongEntityID, Point3f>();
        for (int i = 0; i < 60; i++) {
            var at = anywhere(random);
            positions.put(index.insert(at, LEVEL, "e"), at);
        }
        var ids = new ArrayList<>(positions.keySet());
        ids.sort(null);

        for (int step = 1; step <= 3000; step++) {
            var id = ids.get(random.nextInt(ids.size()));
            var to = anywhere(random);
            index.updateEntity(id, to, LEVEL);
            positions.put(id, to);
            if (step % 250 == 0) {
                assertNoDeadNodes(index, kind + " step " + step);
                var centre = anywhere(random);
                var nearest = ids.stream()
                                 .sorted((x, y) -> Float.compare(positions.get(x).distance(centre),
                                                                 positions.get(y).distance(centre)))
                                 .limit(5)
                                 .toList();
                assertEquals(nearest, index.kNearestNeighbors(centre, 5, Float.MAX_VALUE), kind + " k-NN " + step);
                for (var each : ids) {
                    assertTrue(index.lookup(positions.get(each), LEVEL).contains(each), kind + " lookup " + step);
                }
            }
        }
        for (var id : ids) {
            index.removeEntity(id);
            assertNoDeadNodes(index, kind + " removing " + id);
        }
        assertEquals(0, index.getSpatialIndex().size(), "nothing is left");
    }

    /** Every node holds something or stands above a node that does, and only a node with nodes below is split. */
    private static <K extends SpatialKey<K>> void assertNoDeadNodes(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                    String what) {
        var above = new HashSet<K>();
        for (var key : index.getSpatialIndex().keySet()) {
            for (var parent = key.parent(); parent != null; parent = parent.parent()) {
                above.add(parent);
            }
        }
        var dead = index.getSpatialIndex()
                        .entrySet()
                        .stream()
                        .filter(e -> !above.contains(e.getKey()) && (e.getValue().isEmpty() || e.getValue()
                                                                                                 .hasChildren()))
                        .count();
        assertEquals(0, dead, what + ": empty leaves or split nodes with nothing below, of " + index.getSpatialIndex()
                                                                                                    .size());
    }

    private static void assertQueriesMatchEveryPair(AbstractSpatialIndex<?, LongEntityID, String> index,
                                                    Map<LongEntityID, Byte> levels, String what) {
        var ids = new ArrayList<>(levels.keySet());
        ids.sort(null);
        var expected = new LinkedHashSet<Set<LongEntityID>>();
        for (int i = 0; i < ids.size(); i++) {
            for (int j = i + 1; j < ids.size(); j++) {
                var first = ids.get(i);
                var second = ids.get(j);
                if (index.getEntityBounds(first) == null && index.getEntityBounds(second) != null) {
                    var swap = first;
                    first = second;
                    second = swap;
                }
                if (index.checkCollision(first, second).isPresent()) {
                    expected.add(Set.of(ids.get(i), ids.get(j)));
                }
            }
        }
        var found = new HashSet<Set<LongEntityID>>();
        for (var pair : index.findAllCollisions()) {
            assertTrue(found.add(Set.of(pair.entityId1(), pair.entityId2())), what + ": reported twice");
        }
        assertEquals(expected, found, what + ": findAllCollisions");
        for (var id : ids) {
            var partners = expected.stream()
                                   .filter(pair -> pair.contains(id))
                                   .map(pair -> pair.stream().filter(o -> !o.equals(id)).findFirst().orElseThrow())
                                   .collect(java.util.stream.Collectors.toSet());
            assertEquals(partners, others(index.findCollisions(id), id), what + ": findCollisions " + id);
            assertEquals(partners, others(index.findCollisionsFineGrained(id), id), what + ": fine-grained " + id);
            var position = index.getEntityPosition(id);
            assertTrue(index.lookup(position, levels.get(id)).contains(id),
                       what + ": lookup " + id + " at " + position + " level " + levels.get(id));
        }
    }

    private static Set<LongEntityID> others(List<SpatialIndex.CollisionPair<LongEntityID, String>> pairs,
                                            LongEntityID id) {
        return pairs.stream()
                    .map(pair -> pair.entityId1().equals(id) ? pair.entityId2() : pair.entityId1())
                    .collect(java.util.stream.Collectors.toSet());
    }

    private static <K extends SpatialKey<K>> void assertCollide(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                LongEntityID a, LongEntityID b) {
        assertTrue(index.findAllCollisions()
                        .stream()
                        .anyMatch(c -> Set.of(c.entityId1(), c.entityId2()).equals(Set.of(a, b))),
                   "findAllCollisions misses the pair");
        assertTrue(others(index.findCollisions(a), a).contains(b), "findCollisions of the first misses the second");
        assertTrue(others(index.findCollisions(b), b).contains(a), "findCollisions of the second misses the first");
        assertTrue(others(index.findCollisionsFineGrained(a), a).contains(b), "fine-grained misses the pair");
    }

    /** Merge the children of one split node whose children are all leaves. */
    private static void merge(Kind kind, AbstractSpatialIndex<?, LongEntityID, String> index, Random random) {
        var children = new HashMap<SpatialKey<?>, Set<SpatialKey<?>>>();
        for (var key : index.getSpatialIndex().keySet()) {
            var k = (SpatialKey<?>) key;
            if (k.getLevel() > LEVEL - 2 && k.parent() != null) {
                children.computeIfAbsent((SpatialKey<?>) k.parent(), x -> new LinkedHashSet<>()).add(k);
            }
        }
        var candidates = children.entrySet()
                                 .stream()
                                 .filter(e -> e.getValue().stream().noneMatch(k -> index.hasChildren(cast(k))))
                                 .toList();
        if (!candidates.isEmpty()) {
            var chosen = candidates.get(random.nextInt(candidates.size()));
            balancer(kind, index).mergeNodes(cast(chosen.getValue()), cast(chosen.getKey()));
        }
    }

    /** Places near cell boundaries and in the middle of cells, close enough together to collide. */
    private static Point3f clustered(Random random) {
        float[] anchors = { 100, 128, 256, 512, 640, 900 };
        var y = random.nextInt(3) == 0 ? anchors[random.nextInt(anchors.length)] : 100;
        return p(anchors[random.nextInt(anchors.length)] + random.nextFloat() * 0.16f - 0.08f,
                 y + random.nextFloat() * 0.1f - 0.05f, 100 + random.nextFloat() * 0.1f - 0.05f);
    }

    private static Point3f anywhere(Random random) {
        return p(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000);
    }

    private static EntityBounds box(Point3f at, Random random) {
        var half = random.nextBoolean() ? 0.5f : 200f;
        return new EntityBounds(p(Math.max(0, at.x - half), Math.max(0, at.y - half), Math.max(0, at.z - half)),
                                p(at.x + half, at.y + half, at.z + half));
    }

    @SuppressWarnings("unchecked")
    private static TreeBalancer<?, LongEntityID> balancer(Kind kind,
                                                          AbstractSpatialIndex<?, LongEntityID, String> index) {
        if (kind == Kind.OCTREE) {
            var octree = (Octree<LongEntityID, String>) (Object) index;
            return new OctreeBalancer<>(octree, octree.getEntityManager(), DEPTH, CAPACITY);
        }
        var tetree = (Tetree<LongEntityID, String>) (Object) index;
        return new TetreeBalancer<>(tetree, tetree.getEntityManager(), DEPTH, CAPACITY);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }
}
