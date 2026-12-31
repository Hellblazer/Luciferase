// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityManager;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.function.BiPredicate;
import java.util.function.ToDoubleBiFunction;

/**
 * The boxes of an index's entities, sorted along the Morton curve with a box over each run, for the two queries that go
 * by boxes and not by cells: {@link AbstractSpatialIndex#nearestEntity} and {@link AbstractSpatialIndex#visitEntitiesIn}.
 * The tree is built over the entities' boxes and does not read the index's cells or nodes. A node does keep the union of
 * the boxes of its entities, but a flat index has no hierarchy over its cells by which to prune with those unions, so
 * these queries take their hierarchy from the boxes themselves. It is the same for every kind of index and does not
 * depend on the level an entity was inserted at.
 * <p>
 * An entity's box is its bounds, or with none its position, as for {@link AbstractSpatialIndex#entitiesInRegion}. An
 * entity whose box has a coordinate that is no number meets no region and is at no distance, and is left out.
 * <p>
 * A tree is a snapshot: it is made at one {@link EntityManager#modificationCount()}, never changes, and is current while
 * the count is the same.
 *
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 */
final class EntityBoxTree<ID extends EntityID, Content> {

    /** The most items of a leaf. */
    private static final int LEAF = 4;

    /**
     * The last places, of the greatest coordinate in play, by which a caller's distance may fall short of the distance to
     * the item's box: the rounding of float arithmetic.
     */
    private static final int ROUNDING = 8;

    /** Cells along an axis of the grid whose Morton codes order the items. */
    private static final int CELLS = 1 << MortonCurve.MAX_REFINEMENT_LEVEL;

    private final long      version;
    private final int       size;
    private final ID[]      ids;
    private final Content[] contents;
    /** Six to an item: the low corner and the high corner. */
    private final float[]   items;
    /** Six to a node, laid out as {@link #items}; a node's first child is the next node. */
    private final float[]   boxes;
    /** Of a node: the second child, or, for a leaf, nothing below 0. */
    private final int[]     second;
    private final int[]     from;
    private final int[]     to;
    private int             nodes;

    private record Item<ID, Content>(ID id, Content content, float loX, float loY, float loZ, float hiX, float hiY,
                                     float hiZ, long code) {
    }

    /** The tree of the entities as the manager holds them, at the count {@code version} read before this call. */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> EntityBoxTree<ID, Content> of(
    EntityManager<Key, ID, Content> entities, long version) {
        var found = new ArrayList<Item<ID, Content>>(entities.getEntityCount());
        float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, loZ = Float.MAX_VALUE;
        float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE, hiZ = -Float.MAX_VALUE;
        for (var id : entities.getAllEntityIds()) {
            var bounds = entities.getEntityBounds(id);
            Item<ID, Content> item;
            if (bounds != null) {
                item = new Item<>(id, entities.getEntityContent(id), bounds.getMinX(), bounds.getMinY(),
                                  bounds.getMinZ(), bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ(), 0);
            } else {
                var p = entities.getEntityPosition(id);
                if (p == null) {
                    continue;
                }
                item = new Item<>(id, entities.getEntityContent(id), p.x, p.y, p.z, p.x, p.y, p.z, 0);
            }
            if (Float.isNaN(item.loX) || Float.isNaN(item.loY) || Float.isNaN(item.loZ) || Float.isNaN(item.hiX)
            || Float.isNaN(item.hiY) || Float.isNaN(item.hiZ)) {
                continue;
            }
            found.add(item);
            var x = centre(item.loX, item.hiX);
            var y = centre(item.loY, item.hiY);
            var z = centre(item.loZ, item.hiZ);
            loX = Math.min(loX, x);
            loY = Math.min(loY, y);
            loZ = Math.min(loZ, z);
            hiX = Math.max(hiX, x);
            hiY = Math.max(hiY, y);
            hiZ = Math.max(hiZ, z);
        }
        // one scale for the three axes, so that a flat or long set of items is not cut across its short side first
        var width = Math.max(Math.max((double) hiX - loX, (double) hiY - loY), (double) hiZ - loZ);
        var scale = width > 0 ? (CELLS - 1) / width : 0;
        for (var i = 0; i < found.size(); i++) {
            var item = found.get(i);
            var code = MortonCurve.encode(cell(centre(item.loX, item.hiX), loX, scale),
                                          cell(centre(item.loY, item.hiY), loY, scale),
                                          cell(centre(item.loZ, item.hiZ), loZ, scale));
            found.set(i, new Item<>(item.id, item.content, item.loX, item.loY, item.loZ, item.hiX, item.hiY, item.hiZ,
                                    code));
        }
        found.sort(Comparator.comparingLong(Item::code));
        return new EntityBoxTree<>(found, version);
    }

    /** The middle of a side of a box; nothing for a side without ends, which then only orders its item. */
    private static float centre(float lo, float hi) {
        var centre = lo * 0.5f + hi * 0.5f;
        return Float.isFinite(centre) ? centre : 0;
    }

    private static int cell(float at, float lo, double scale) {
        return (int) Math.max(0, Math.min(CELLS - 1, ((double) at - lo) * scale));
    }

    @SuppressWarnings("unchecked")
    private EntityBoxTree(ArrayList<Item<ID, Content>> sorted, long version) {
        this.version = version;
        size = sorted.size();
        ids = (ID[]) new EntityID[size];
        contents = (Content[]) new Object[size];
        items = new float[6 * size];
        var codes = new long[size];
        for (var i = 0; i < size; i++) {
            var item = sorted.get(i);
            ids[i] = item.id;
            contents[i] = item.content;
            codes[i] = item.code;
            var at = 6 * i;
            items[at] = item.loX;
            items[at + 1] = item.loY;
            items[at + 2] = item.loZ;
            items[at + 3] = item.hiX;
            items[at + 4] = item.hiY;
            items[at + 5] = item.hiZ;
        }
        var most = Math.max(1, 2 * size);
        boxes = new float[6 * most];
        second = new int[most];
        from = new int[most];
        to = new int[most];
        if (size > 0) {
            build(codes, 0, size);
        }
    }

    long version() {
        return version;
    }

    /** Make the node of the items {@code [first, end)}, and those below it, and answer which it is. */
    private int build(long[] codes, int first, int end) {
        var node = nodes++;
        from[node] = first;
        to[node] = end;
        var at = 6 * node;
        if (end - first <= LEAF) {
            second[node] = -1;
            System.arraycopy(items, 6 * first, boxes, at, 6);
            for (var i = first + 1; i < end; i++) {
                cover(at, items, 6 * i);
            }
            return node;
        }
        var split = split(codes, first, end);
        var one = build(codes, first, split);
        var two = build(codes, split, end);
        second[node] = two;
        System.arraycopy(boxes, 6 * one, boxes, at, 6);
        cover(at, boxes, 6 * two);
        return node;
    }

    /**
     * Where the run is cut: at the highest bit of the Morton code in which its ends differ, which is a plane across the
     * grid, or in half where all its codes are one.
     */
    private static int split(long[] codes, int first, int end) {
        var differ = codes[first] ^ codes[end - 1];
        if (differ == 0) {
            return (first + end) >>> 1;
        }
        var bit = Long.highestOneBit(differ);
        var lo = first;
        var hi = end - 1;
        while (hi - lo > 1) {
            var middle = (lo + hi) >>> 1;
            if ((codes[middle] & bit) == 0) {
                lo = middle;
            } else {
                hi = middle;
            }
        }
        return hi;
    }

    /** Grow the box at {@code at} to hold the one at {@code other} of {@code of}. */
    private void cover(int at, float[] of, int other) {
        for (var axis = 0; axis < 3; axis++) {
            boxes[at + axis] = Math.min(boxes[at + axis], of[other + axis]);
            boxes[at + 3 + axis] = Math.max(boxes[at + 3 + axis], of[other + 3 + axis]);
        }
    }

    // Region

    /** See {@link AbstractSpatialIndex#visitEntitiesIn}. */
    boolean visit(VolumeBounds region, BiPredicate<? super ID, ? super Content> visitor) {
        return size == 0 || !meets(boxes, 0, region) || visit(0, region, visitor);
    }

    private boolean visit(int node, VolumeBounds region, BiPredicate<? super ID, ? super Content> visitor) {
        if (second[node] < 0) {
            for (var i = from[node]; i < to[node]; i++) {
                if (meets(items, 6 * i, region) && !visitor.test(ids[i], contents[i])) {
                    return false;
                }
            }
            return true;
        }
        var one = node + 1;
        if (meets(boxes, 6 * one, region) && !visit(one, region, visitor)) {
            return false;
        }
        var two = second[node];
        return !meets(boxes, 6 * two, region) || visit(two, region, visitor);
    }

    private static boolean meets(float[] box, int at, VolumeBounds region) {
        return box[at] <= region.maxX() && box[at + 3] >= region.minX() && box[at + 1] <= region.maxY()
        && box[at + 4] >= region.minY() && box[at + 2] <= region.maxZ() && box[at + 5] >= region.minZ();
    }

    // Nearest

    /** The state of one nearest query. */
    private final class Search {
        private final float                                        x, y, z;
        private final double                                       maxDistance;
        private final ToDoubleBiFunction<? super ID, ? super Content> distance;
        private final double                                       far;
        private int                                                best  = -1;
        private double                                             found = Double.POSITIVE_INFINITY;
        /** The square of the farthest a box may be and still hold an answer. */
        private double                                             reach;

        private Search(Point3f query, double maxDistance,
                       ToDoubleBiFunction<? super ID, ? super Content> distance) {
            x = query.x;
            y = query.y;
            z = query.z;
            this.maxDistance = maxDistance;
            this.distance = distance;
            far = Math.max(Math.max(Math.abs(x), Math.abs(y)), Math.abs(z));
            reach = reach(maxDistance);
        }

        private double reach(double limit) {
            if (limit == Double.POSITIVE_INFINITY) {
                return limit;
            }
            var within = limit + ROUNDING * (double) Math.ulp((float) (far + limit));
            return within * within;
        }

        /** The square of the distance from the query to the box. */
        private double toBox(float[] box, int at) {
            var dx = Math.max(Math.max((double) box[at] - x, (double) x - box[at + 3]), 0);
            var dy = Math.max(Math.max((double) box[at + 1] - y, (double) y - box[at + 4]), 0);
            var dz = Math.max(Math.max((double) box[at + 2] - z, (double) z - box[at + 5]), 0);
            return dx * dx + dy * dy + dz * dz;
        }

        private void leaf(int node) {
            for (var i = from[node]; i < to[node]; i++) {
                if (toBox(items, 6 * i) > reach) {
                    continue;
                }
                var here = distance.applyAsDouble(ids[i], contents[i]);
                if (here < 0) {
                    throw new IllegalArgumentException("distance to " + ids[i] + " is negative: " + here);
                }
                // a distance that is no number is neither at most the maximum nor anything else
                if (here <= maxDistance && (best < 0 || here < found
                                            || here == found && ids[i].compareTo(ids[best]) < 0)) {
                    best = i;
                    found = here;
                    reach = reach(found);
                }
            }
        }

        private void descend(int node) {
            if (second[node] < 0) {
                leaf(node);
                return;
            }
            var near = node + 1;
            var other = second[node];
            var nearer = toBox(boxes, 6 * near);
            var farther = toBox(boxes, 6 * other);
            if (farther < nearer) {
                var node0 = near;
                near = other;
                other = node0;
                var distance0 = nearer;
                nearer = farther;
                farther = distance0;
            }
            if (nearer <= reach) {
                descend(near);
            }
            if (farther <= reach) {
                descend(other);
            }
        }
    }

    /** See {@link AbstractSpatialIndex#nearestEntity}. */
    AbstractSpatialIndex.NearestEntity<ID, Content> nearest(Point3f query, double maxDistance,
                                                           ToDoubleBiFunction<? super ID, ? super Content> distance) {
        if (size == 0) {
            return null;
        }
        var search = new Search(query, maxDistance, distance);
        if (search.toBox(boxes, 0) <= search.reach) {
            search.descend(0);
        }
        return search.best < 0 ? null
                               : new AbstractSpatialIndex.NearestEntity<>(ids[search.best], contents[search.best],
                                                                          search.found);
    }
}
