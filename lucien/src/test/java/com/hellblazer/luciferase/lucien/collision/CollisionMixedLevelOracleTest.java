// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex.CollisionPair;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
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
 * Collision queries find every colliding pair, once, whatever levels the two entities are filed at. The oracle tests
 * every pair of entities from their positions and boxes: two boxes collide when they overlap, a point collides with a
 * box that holds it, and two points collide within 0.1 of one another.
 *
 * @author hal.hildebrand
 */
class CollisionMixedLevelOracleTest {

    enum Index {
        // the prism takes positions below x + y = its world size, the others anywhere in the root cube
        OCTREE(1 << 21, 0.99f), TETREE(1 << 21, 0.99f), SFC_ARRAY(1 << 21, 0.99f), PRISM(1 << 16, 0.45f),
        PYRAMID(1 << 21, 0.99f);

        private final float world;
        private final float reach;

        Index(float world, float reach) {
            this.world = world;
            this.reach = reach;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 18);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 18);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 18);
                case PRISM -> new Prism<LongEntityID, String>(ids, world, 18);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 18);
            };
        }
    }

    private record Item(Point3f position, EntityBounds bounds, byte level) {
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void everyCollidingPairIsFoundOnce(Index kind) {
        for (int pass = 0; pass < 8; pass++) {
            // each seed as the index comes, and with boxes filed in coarser cells under a small spanning limit
            var seed = pass / 2;
            var limited = pass % 2 == 1;
            var index = limited ? SmallSpanLimit.apply(kind.create()) : kind.create();
            var items = fill(kind, index, new Random(seed));
            if (limited) {
                // the levels are at least 4 for seven entities in eight, and a wide box takes more than the limit there
                var boxes = items.keySet().stream().filter(id -> items.get(id).bounds != null).toList();
                assertTrue(SmallSpanLimit.spansWithin(index, boxes), "the boxes are spanned within the limit");
                assertTrue(boxes.stream()
                                .anyMatch(id -> SmallSpanLimit.filedCoarser(index, id, items.get(id).level)),
                           "a box filed coarser");
            }
            var expected = new HashSet<Set<LongEntityID>>();
            var ids = new ArrayList<>(items.keySet());
            for (int i = 0; i < ids.size(); i++) {
                for (int j = i + 1; j < ids.size(); j++) {
                    if (collide(items.get(ids.get(i)), items.get(ids.get(j)))) {
                        expected.add(Set.of(ids.get(i), ids.get(j)));
                    }
                }
            }
            assertTrue(expected.size() > 100, "the scene collides: " + expected.size());

            assertPairs("findAllCollisions, seed " + seed, expected, index.findAllCollisions());

            for (var id : ids) {
                var own = new HashSet<Set<LongEntityID>>();
                expected.stream().filter(pair -> pair.contains(id)).forEach(own::add);
                assertPairs("findCollisions of " + items.get(id) + ", seed " + seed, own, index.findCollisions(id));
                assertPairs("findCollisionsFineGrained of " + items.get(id) + ", seed " + seed, own,
                            index.findCollisionsFineGrained(id));
            }

            var region = new Spatial.Cube(0, 0, 0, kind.world / 8);
            var inside = new HashSet<Set<LongEntityID>>();
            expected.stream()
                    .filter(pair -> pair.stream().allMatch(id -> inRegion(items.get(id), region)))
                    .forEach(inside::add);
            assertTrue(inside.size() > 10, "the region collides: " + inside.size());
            assertPairs("findCollisionsInRegion, seed " + seed, inside, index.findCollisionsInRegion(region));
        }
    }

    private static void assertPairs(String what, Set<Set<LongEntityID>> expected,
                                    List<CollisionPair<LongEntityID, String>> found) {
        var pairs = new HashSet<Set<LongEntityID>>();
        var twice = new ArrayList<Set<LongEntityID>>();
        for (var collision : found) {
            var pair = Set.of(collision.entityId1(), collision.entityId2());
            if (!pairs.add(pair)) {
                twice.add(pair);
            }
        }
        assertEquals(List.of(), twice, () -> what + ": pairs reported twice");
        var missed = new HashSet<>(expected);
        missed.removeAll(pairs);
        var extra = new HashSet<>(pairs);
        extra.removeAll(expected);
        assertTrue(missed.isEmpty() && extra.isEmpty(),
                   () -> what + ": " + missed.size() + " of " + expected.size() + " missed, " + extra.size() + " extra");
    }

    /**
     * Clusters of entities close enough to collide, each entity filed at a level of its own: points within 0.1 of one
     * another, boxes around them, and boxes wide enough to reach entities filed in cells far from their own. Positions
     * include the origin.
     */
    private static Map<LongEntityID, Item> fill(Index kind, AbstractSpatialIndex<?, LongEntityID, String> index,
                                                Random random) {
        var items = new LinkedHashMap<LongEntityID, Item>();
        var anchors = new ArrayList<Point3f>();
        anchors.add(new Point3f(0, 0, 0));
        for (int i = 0; i < 60; i++) {
            // half of them near the origin, where the region is
            var reach = kind.world * (i % 2 == 0 ? 0.125f : kind.reach);
            anchors.add(new Point3f(random.nextFloat() * reach, random.nextFloat() * reach,
                                    random.nextFloat() * reach));
        }
        for (var anchor : anchors) {
            for (int i = 0; i < 6; i++) {
                var position = new Point3f(anchor.x + random.nextFloat() * 0.08f, anchor.y + random.nextFloat() * 0.08f,
                                           anchor.z + random.nextFloat() * 0.08f);
                EntityBounds bounds = null;
                if (i >= 3) {
                    var half = i == 5 && random.nextInt(4) == 0 ? 500 + random.nextFloat() * 3000
                                                               // wide enough not to round to a box of
                                                               // zero size, which has a rule of its own
                                                               : 0.5f + random.nextFloat() * 4;
                    bounds = new EntityBounds(
                    new Point3f(Math.max(0, position.x - half), Math.max(0, position.y - half),
                                Math.max(0, position.z - half)),
                    new Point3f(position.x + half, position.y + half, position.z + half));
                }
                var level = (byte) (random.nextInt(8) == 0 ? random.nextInt(3) : 4 + random.nextInt(15));
                var id = new LongEntityID(items.size() + 1_000);
                if (bounds == null) {
                    index.insert(id, position, level, "point");
                } else {
                    index.insert(id, position, level, "box", bounds);
                }
                items.put(id, new Item(position, bounds, level));
            }
        }
        return items;
    }

    private static boolean collide(Item a, Item b) {
        if (a.bounds != null && b.bounds != null) {
            var min = a.bounds.getMin();
            var max = a.bounds.getMax();
            return max.x >= b.bounds.getMinX() && min.x <= b.bounds.getMaxX() && max.y >= b.bounds.getMinY()
            && min.y <= b.bounds.getMaxY() && max.z >= b.bounds.getMinZ() && min.z <= b.bounds.getMaxZ();
        }
        if (a.bounds == null && b.bounds == null) {
            return a.position.distance(b.position) <= 0.1f;
        }
        var box = a.bounds != null ? a.bounds : b.bounds;
        var p = a.bounds != null ? b.position : a.position;
        return holds(box, p);
    }

    private static boolean holds(EntityBounds box, Point3f p) {
        return p.x >= box.getMinX() && p.x <= box.getMaxX() && p.y >= box.getMinY() && p.y <= box.getMaxY()
        && p.z >= box.getMinZ() && p.z <= box.getMaxZ();
    }

    private static boolean inRegion(Item item, Spatial.Cube region) {
        var maxX = region.originX() + region.extent();
        var maxY = region.originY() + region.extent();
        var maxZ = region.originZ() + region.extent();
        if (item.bounds == null) {
            var p = item.position;
            return p.x >= region.originX() && p.x <= maxX && p.y >= region.originY() && p.y <= maxY
            && p.z >= region.originZ() && p.z <= maxZ;
        }
        return item.bounds.getMaxX() >= region.originX() && item.bounds.getMinX() <= maxX
        && item.bounds.getMaxY() >= region.originY() && item.bounds.getMinY() <= maxY
        && item.bounds.getMaxZ() >= region.originZ() && item.bounds.getMinZ() <= maxZ;
    }
}
