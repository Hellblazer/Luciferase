// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.geometry.MortonCurve;

import java.util.Arrays;
import java.util.Comparator;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntToDoubleFunction;

/**
 * A fixed set of axis-aligned boxes, sorted along the Morton curve with a box over each run. A box is known by its place
 * in the array the tree was made of. The boxes may lie anywhere a float can: there is no grid they must be in, and no
 * negative coordinate or size is refused. Where many boxes fall in one cell of the grid that orders them, as all the
 * near ones do beside one very far off, they are ordered again on a grid over their own extent.
 * <p>
 * Made once and never changed, and may be searched from many threads. Making it takes n log n.
 */
public final class BoxTree {

    /** The most items of a leaf. */
    private static final int LEAF = 4;

    /** Cells along an axis of the grid whose Morton codes order the items. */
    private static final int CELLS = 1 << MortonCurve.MAX_REFINEMENT_LEVEL;

    /**
     * The last places, of the greatest coordinate in play, by which a caller's distance may fall short of the distance to
     * the item's box: the rounding of float arithmetic.
     */
    private static final int ROUNDING = 8;

    private final int     size;
    /** In the order of the tree: which box of those given each item is. */
    private final int[]   given;
    /** Six to an item, in the order of the tree: the low corner and the high corner. */
    private final float[] items;
    /** Six to a node, laid out as {@link #items}; a node's first child is the next node. */
    private final float[] boxes;
    /** Of a node: the second child, or, for a leaf, nothing below 0. */
    private final int[]   second;
    private final int[]   from;
    private final int[]   to;
    private       int     nodes;

    private record Item(long code, int box) {
    }

    /** As {@link #of}, without its checks; the array is read and not kept. */
    BoxTree(float[] corners) {
        size = corners.length / 6;
        var order = new Item[size];
        for (var i = 0; i < size; i++) {
            order[i] = new Item(0, i);
        }
        quantize(corners, order, 0, size);
        var most = Math.max(1, 2 * size);
        second = new int[most];
        from = new int[most];
        to = new int[most];
        if (size > 0) {
            build(corners, order, 0, size);
        }
        given = new int[size];
        items = new float[6 * size];
        for (var i = 0; i < size; i++) {
            given[i] = order[i].box;
            System.arraycopy(corners, 6 * given[i], items, 6 * i, 6);
        }
        boxes = new float[6 * most];
        // a node comes before its children
        for (var node = nodes - 1; node >= 0; node--) {
            var at = 6 * node;
            if (second[node] < 0) {
                System.arraycopy(items, 6 * from[node], boxes, at, 6);
                for (var i = from[node] + 1; i < to[node]; i++) {
                    cover(at, items, 6 * i);
                }
            } else {
                System.arraycopy(boxes, 6 * (node + 1), boxes, at, 6);
                cover(at, boxes, 6 * second[node]);
            }
        }
    }

    /**
     * The tree of the boxes: six numbers to a box, its low corner and then its high corner.
     *
     * @throws IllegalArgumentException if the length is not a multiple of six, a number is no number, or a low corner is
     *                                  above its high corner
     */
    public static BoxTree of(float[] corners) {
        if (corners.length % 6 != 0) {
            throw new IllegalArgumentException("not six numbers to a box: " + corners.length);
        }
        for (var i = 0; i < corners.length; i += 6) {
            for (var axis = 0; axis < 3; axis++) {
                if (!(corners[i + axis] <= corners[i + 3 + axis])) {
                    throw new IllegalArgumentException("box " + i / 6 + " is no box");
                }
            }
        }
        return new BoxTree(corners);
    }

    /** How many boxes there are. */
    public int size() {
        return size;
    }

    /**
     * Order the items {@code [first, end)} along the curve of a grid over the middles of their boxes; false, and nothing
     * done, when their middles are all one.
     */
    private static boolean quantize(float[] corners, Item[] order, int first, int end) {
        float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, loZ = Float.MAX_VALUE;
        float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE, hiZ = -Float.MAX_VALUE;
        for (var i = first; i < end; i++) {
            var at = 6 * order[i].box;
            var x = centre(corners[at], corners[at + 3]);
            var y = centre(corners[at + 1], corners[at + 4]);
            var z = centre(corners[at + 2], corners[at + 5]);
            loX = Math.min(loX, x);
            loY = Math.min(loY, y);
            loZ = Math.min(loZ, z);
            hiX = Math.max(hiX, x);
            hiY = Math.max(hiY, y);
            hiZ = Math.max(hiZ, z);
        }
        // one scale for the three axes, so that a flat or long set of items is not cut across its short side first
        var width = Math.max(Math.max((double) hiX - loX, (double) hiY - loY), (double) hiZ - loZ);
        if (!(width > 0)) {
            return false;
        }
        var scale = (CELLS - 1) / width;
        for (var i = first; i < end; i++) {
            var at = 6 * order[i].box;
            var code = MortonCurve.encode(cell(centre(corners[at], corners[at + 3]), loX, scale),
                                          cell(centre(corners[at + 1], corners[at + 4]), loY, scale),
                                          cell(centre(corners[at + 2], corners[at + 5]), loZ, scale));
            order[i] = new Item(code, order[i].box);
        }
        Arrays.sort(order, first, end, Comparator.comparingLong(Item::code));
        return true;
    }

    /** The middle of a side of a box; nothing for a side without ends, which then only orders its item. */
    private static float centre(float lo, float hi) {
        var centre = lo * 0.5f + hi * 0.5f;
        return Float.isFinite(centre) ? centre : 0;
    }

    private static int cell(float at, float lo, double scale) {
        return (int) Math.max(0, Math.min(CELLS - 1, ((double) at - lo) * scale));
    }

    /** Make the node of the items {@code [first, end)}, and those below it, and answer which it is. */
    private int build(float[] corners, Item[] order, int first, int end) {
        var node = nodes++;
        from[node] = first;
        to[node] = end;
        if (end - first <= LEAF) {
            second[node] = -1;
            return node;
        }
        // a run in one cell of its grid is put on a grid of its own, unless the middles of its boxes are all one
        if (order[first].code == order[end - 1].code) {
            quantize(corners, order, first, end);
        }
        var split = split(order, first, end);
        build(corners, order, first, split);
        second[node] = build(corners, order, split, end);
        return node;
    }

    /**
     * Where the run is cut: at the highest bit of the Morton code in which its ends differ, which is a plane across the
     * grid, or in half where all its codes are one.
     */
    private static int split(Item[] order, int first, int end) {
        var differ = order[first].code ^ order[end - 1].code;
        if (differ == 0) {
            return (first + end) >>> 1;
        }
        var bit = Long.highestOneBit(differ);
        var lo = first;
        var hi = end - 1;
        while (hi - lo > 1) {
            var middle = (lo + hi) >>> 1;
            if ((order[middle].code & bit) == 0) {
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

    /**
     * Call the visitor with every box that meets or touches the region from (loX, loY, loZ) to (hiX, hiY, hiZ), each
     * once, in no particular order, until it answers false.
     *
     * @return whether the visitor never answered false
     */
    public boolean visit(float loX, float loY, float loZ, float hiX, float hiY, float hiZ, IntPredicate visitor) {
        var region = new float[] { loX, loY, loZ, hiX, hiY, hiZ };
        return size == 0 || !meets(boxes, 0, region) || visit(0, region, visitor);
    }

    private boolean visit(int node, float[] region, IntPredicate visitor) {
        if (second[node] < 0) {
            for (var i = from[node]; i < to[node]; i++) {
                if (meets(items, 6 * i, region) && !visitor.test(given[i])) {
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

    private static boolean meets(float[] box, int at, float[] region) {
        return box[at] <= region[3] && box[at + 3] >= region[0] && box[at + 1] <= region[4]
        && box[at + 4] >= region[1] && box[at + 2] <= region[5] && box[at + 5] >= region[2];
    }

    // Nearest

    /**
     * The box whose content is nearest to (x, y, z) by {@code distance}, and of equals the first given; -1 when none is
     * within {@code maxDistance}. The distance to a box's content is no less than the distance to the box, which is how
     * the search passes boxes by, and is not negative.
     *
     * @param maxDistance the farthest an answer may be, itself included; infinite for no limit
     * @throws IllegalArgumentException for a point that is not finite, a {@code maxDistance} that is negative or no
     *                                  number, or a negative distance
     */
    public int nearest(float x, float y, float z, double maxDistance, IntToDoubleFunction distance) {
        var found = nearest(x, y, z, maxDistance, distance, Integer::compare);
        return found == null ? -1 : found.box();
    }

    /** A box, how far its content is, and how many boxes the search measured to know it. */
    record Found(int box, double distance, int measured) {
    }

    /** As {@link #nearest}, with {@code order} to say which of two boxes at one distance is the answer. */
    Found nearest(float x, float y, float z, double maxDistance, IntToDoubleFunction distance,
                  IntBinaryOperator order) {
        // from a point without end the distance to a box without end is no number, and the box would be passed by
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            throw new IllegalArgumentException("query point is not finite: " + x + ", " + y + ", " + z);
        }
        if (!(maxDistance >= 0)) {
            throw new IllegalArgumentException("maxDistance must be at least zero: " + maxDistance);
        }
        if (size == 0) {
            return null;
        }
        var search = new Search(x, y, z, maxDistance, distance, order);
        if (search.toBox(boxes, 0) <= search.reach) {
            search.descend(0);
        }
        return search.best < 0 ? null : new Found(search.best, search.found, search.measured);
    }

    /** The state of one nearest query. */
    private final class Search {
        private final float               x, y, z;
        private final double              maxDistance;
        private final IntToDoubleFunction distance;
        private final IntBinaryOperator   order;
        private final double              far;
        private       int                 best  = -1;
        private       double              found = Double.POSITIVE_INFINITY;
        private       int                 measured;
        /** The square of the farthest a box may be and still hold an answer. */
        private       double              reach;

        private Search(float x, float y, float z, double maxDistance, IntToDoubleFunction distance,
                       IntBinaryOperator order) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.maxDistance = maxDistance;
            this.distance = distance;
            this.order = order;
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
                measured++;
                if (toBox(items, 6 * i) > reach) {
                    continue;
                }
                var box = given[i];
                var here = distance.applyAsDouble(box);
                if (here < 0) {
                    throw new IllegalArgumentException("distance to box " + box + " is negative: " + here);
                }
                // a distance that is no number is neither at most the maximum nor anything else
                if (here <= maxDistance && (best < 0 || here < found
                                            || here == found && order.applyAsInt(box, best) < 0)) {
                    best = box;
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
}
