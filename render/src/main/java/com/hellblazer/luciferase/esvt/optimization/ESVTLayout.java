/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.optimization;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;

/**
 * Reorders the nodes of an ESVT tree and keeps it readable (Luciferase-r8jrw).
 *
 * <p>The format fixes what a reorder may do. A node reaches its children through one relative child pointer, and its
 * children sit at that pointer one after the other, in slot order: child slot k of a node with child mask m is at
 * {@code pointer + popcount(m & ((1 << k) - 1))}. So the unit that can move is a <em>sibling block</em>, all the
 * children of one node, and a block always keeps its internal order. Node 0, the root, stays first. A block may go
 * anywhere in the array, and the parent's pointer is then rewritten as the new relative offset.
 *
 * <p>{@link #relayout} takes a block order policy and does the whole job:
 * <ul>
 *   <li>places each block after the block of its parent, by depth first (a block's first child's block follows it) or
 *       breadth first (blocks in level order);</li>
 *   <li>when {@code lineNodes} is above 1, keeps a block inside one run of {@code lineNodes} nodes (a cache line)
 *       where it can. At the start of a line the order's next block is taken if it fills the line or if a ready block
 *       of the complementary size exists (a pair of blocks that add up to the line); otherwise a block that closes
 *       the line that way is taken in its place, and if none does the order's block starts the line anyway. Inside a
 *       line the largest ready block that fits what is left is placed next (greedy fill), which may leave a gap that
 *       nothing ready fits. It adds no padding node: a padding node would be a node no reader reaches, and
 *       {@code ESVTStructureValidator} counts every node, so padding would make a valid tree fail it. Where no ready
 *       block fits the rest of a line, the next block in the order is placed across the boundary, and
 *       {@link #blocksStraddling} counts those. Blocks taken out of turn are limited to the same level (breadth
 *       first) or to the newest 32 ready blocks (depth first, in a tree too large for every offset to be direct), so
 *       a parent does not point far ahead;</li>
 *   <li>rewrites every child pointer, makes a far pointer for an offset above 32767 (15 bits) and uses no far pointer
 *       for one that fits, so the far table is rebuilt, with equal offsets sharing an entry;</li>
 *   <li>moves {@code leafVoxelCoords} with its leaves. The voxel coordinates are indexed by the ordinal of a leaf
 *       (a node with no children) in node order, so they are permuted to the new node order.</li>
 * </ul>
 * The contour array is not reordered: each node keeps its contour pointer, and the pointer still names the same
 * values.
 *
 * <p>Input that is not a tree is returned as it is, with a warning: a node reached twice, a child block outside the
 * array or a node no pointer reaches. Only a tree the reader can traverse is a tree this class can prove it
 * preserves.
 *
 * @author hal.hildebrand
 */
public final class ESVTLayout {

    private static final Logger log = LoggerFactory.getLogger(ESVTLayout.class);

    /** Largest relative child offset a node holds directly: the child pointer field has 15 bits. */
    public static final int MAX_DIRECT_OFFSET = (1 << 15) - 1;

    /**
     * Far pointer entries: a far node holds an index into the table in the same 15 bit field. A test lowers the cap
     * through {@link #relayoutOrNull(ESVTData, Order, int, int)} to reach the table-full path with a small tree.
     */
    static final int MAX_FAR_ENTRIES = MAX_DIRECT_OFFSET + 1;

    /** A node has at most 8 children. */
    private static final int MAX_BLOCK = 8;

    /** How far down the ready blocks, in the order's own sequence, a block may be taken to fill a line. */
    private static final int WINDOW = 32;

    /** The order in which sibling blocks are placed. */
    public enum Order {
        /** A block is followed by the block of its first child with children, then that child's subtree. */
        DEPTH_FIRST,
        /** Blocks in level order: every block of one level, then every block of the next. */
        BREADTH_FIRST
    }

    private ESVTLayout() {
    }

    /** Where each node's child block is, from the pointers; null when the data is not a tree. */
    private record Blocks(int[] start, int[] size) {}

    /**
     * Reorder the sibling blocks of {@code data} and rewrite every pointer.
     *
     * @param data      the tree
     * @param order     the order of the blocks
     * @param lineNodes the number of nodes in a cache line; a block is kept inside one line where possible. 1 asks for
     *                  no alignment. 8 is a 64 byte line of 8 byte nodes.
     * @return the reordered tree, or {@code data} itself when it is not a tree or the pointers cannot be written
     */
    public static ESVTData relayout(ESVTData data, Order order, int lineNodes) {
        var result = relayoutOrNull(data, order, lineNodes);
        return result != null ? result : data;
    }

    /** As {@link #relayout}, but null when the pointers cannot be written; a tree of fewer than 2 nodes is returned. */
    static ESVTData relayoutOrNull(ESVTData data, Order order, int lineNodes) {
        return relayoutOrNull(data, order, lineNodes, MAX_FAR_ENTRIES);
    }

    /** As {@link #relayoutOrNull(ESVTData, Order, int)} with a far table of at most {@code maxFarEntries} entries. */
    static ESVTData relayoutOrNull(ESVTData data, Order order, int lineNodes, int maxFarEntries) {
        var nodes = data.nodes();
        int n = nodes.length;
        if (n < 2) {
            return data;
        }
        var blocks = blocksOf(data);
        if (blocks == null) {
            log.warn("The {} nodes are not a tree (a node reached twice, a block out of bounds or a node no pointer "
                     + "reaches); layout left as it is", n);
            return data;
        }
        int[] start = blocks.start;
        int[] size = blocks.size;
        boolean fifo = order == Order.BREADTH_FIRST;

        // Place blocks. Ready blocks wait in one queue per block size; the next block is the one the order prefers
        // among those that fit the rest of the line.
        @SuppressWarnings("unchecked")
        ArrayDeque<Integer>[] ready = new ArrayDeque[MAX_BLOCK + 1];
        for (int s = 1; s <= MAX_BLOCK; s++) {
            ready[s] = new ArrayDeque<>();
        }
        long[] seq = new long[n];
        int[] depth = new int[n];
        boolean bounded = n > MAX_DIRECT_OFFSET + 1;
        long counter = 0;
        int[] newPos = new int[n];
        int[] newStart = new int[n];
        int cursor = 1;
        int pending = 0;
        for (int i = 0; i < n; i++) {
            if (size[i] > 0) {
                pending++;
            }
        }
        if (size[0] > 0) {
            ready[size[0]].addLast(0);
            seq[0] = counter++;
        }
        while (pending > 0) {
            int owner = pick(ready, seq, depth, fifo, bounded, lineNodes, cursor);
            newStart[owner] = cursor;
            pending--;
            int sz = size[owner];
            for (int k = 0; k < sz; k++) {
                newPos[start[owner] + k] = cursor + k;
            }
            cursor += sz;
            // Depth first pops the most recently ready block, so its first child's block is made ready last
            for (int k = 0; k < sz; k++) {
                int child = start[owner] + (fifo ? k : sz - 1 - k);
                if (size[child] > 0) {
                    ready[size[child]].addLast(child);
                    seq[child] = counter++;
                    depth[child] = depth[owner] + 1;
                }
            }
        }
        if (cursor != n) {
            throw new IllegalStateException("Layout placed " + cursor + " of " + n + " nodes");
        }

        // Write the nodes with their pointers
        var out = new ESVTNodeUnified[n];
        var far = new LinkedHashMap<Integer, Integer>();
        for (int i = 0; i < n; i++) {
            var old = nodes[i];
            var copy = new ESVTNodeUnified(old.getChildDescriptor(), old.getContourDescriptor());
            if (size[i] > 0) {
                int offset = newStart[i] - newPos[i];
                if (offset <= MAX_DIRECT_OFFSET) {
                    copy.setFar(false);
                    copy.setChildPtr(offset);
                } else {
                    Integer index = far.get(offset);
                    if (index == null) {
                        if (far.size() >= maxFarEntries) {
                            log.warn("Layout needs more than {} far pointers; the 15 bit far index cannot name them, "
                                     + "layout left as it is", maxFarEntries);
                            return null;
                        }
                        index = far.size();
                        far.put(offset, index);
                    }
                    copy.setChildPtr(index);
                    copy.setFar(true);
                }
            }
            out[newPos[i]] = copy;
        }
        int[] farPointers = new int[far.size()];
        for (var e : far.entrySet()) {
            farPointers[e.getValue()] = e.getKey();
        }

        var builder = ESVTData.builder(data).nodes(out).farPointers(farPointers);
        builder.leafVoxelCoords(permuteLeafVoxelCoords(data, newPos));
        return builder.build();
    }

    /**
     * The block to place next. At the start of a line (or with no alignment) the block the order prefers (oldest first
     * when {@code fifo}, newest first otherwise), but among the blocks that can close the line: those that fill it
     * alone or whose complement, the block that fills the rest, is ready too. Inside a line, the largest ready block
     * that fits what is left, the order's preferred one among blocks of that size. When no block fits, the order's
     * preferred block, which crosses the line.
     *
     * <p>A block is only taken in place of the order's own pick when it is near it: for breadth first, of the same
     * level (so a level stays together); for depth first, within {@link #WINDOW} blocks of it, and only when
     * {@code bounded}. A block taken from far down the ready blocks is placed long before its turn, and its parent
     * then points a long way forward, which costs far pointers; in a tree of fewer than 32768 nodes no pointer is far,
     * so the depth-first window is not applied there.
     */
    private static int pick(ArrayDeque<Integer>[] ready, long[] seq, int[] depth, boolean fifo, boolean bounded,
                            int lineNodes, int cursor) {
        int remaining = lineNodes > 1 ? lineNodes - cursor % lineNodes : Integer.MAX_VALUE;
        boolean lineStart = remaining == lineNodes || lineNodes <= 1;
        // The block the order itself would place, and so what may be placed in its stead
        int edgeOwner = -1;
        for (int s = 1; s <= MAX_BLOCK; s++) {
            if (!ready[s].isEmpty()) {
                int candidate = head(ready[s], fifo);
                if (edgeOwner < 0 || preferred(seq[candidate], seq[edgeOwner], fifo)) {
                    edgeOwner = candidate;
                }
            }
        }
        int size = -1;
        if (!lineStart) {
            for (int s = Math.min(remaining, MAX_BLOCK); s >= 1 && size < 0; s--) {
                if (!ready[s].isEmpty() && near(head(ready[s], fifo), edgeOwner, seq, depth, fifo, bounded)) {
                    size = s;
                }
            }
        }
        if (size < 0) {
            int anySize = -1;
            int closingSize = -1;
            for (int s = 1; s <= MAX_BLOCK; s++) {
                if (ready[s].isEmpty()) {
                    continue;
                }
                int candidate = head(ready[s], fifo);
                if (anySize < 0 || preferred(seq[candidate], seq[head(ready[anySize], fifo)], fifo)) {
                    anySize = s;
                }
                int need = lineNodes - s;
                boolean closes = lineNodes <= 1 || need <= 0 || need > MAX_BLOCK
                                 || (!ready[need].isEmpty() && ready[need].size() >= (need == s ? 2 : 1)
                                     && near(head(ready[need], fifo), edgeOwner, seq, depth, fifo, bounded));
                if (closes && near(candidate, edgeOwner, seq, depth, fifo, bounded)
                    && (closingSize < 0 || preferred(seq[candidate], seq[head(ready[closingSize], fifo)], fifo))) {
                    closingSize = s;
                }
            }
            size = closingSize >= 0 ? closingSize : anySize;
        }
        return fifo ? ready[size].pollFirst() : ready[size].pollLast();
    }

    /** Whether {@code candidate} may be placed in the place of {@code edge}, the block the order would place. */
    private static boolean near(int candidate, int edge, long[] seq, int[] depth, boolean fifo, boolean bounded) {
        if (fifo) {
            return depth[candidate] == depth[edge];
        }
        return !bounded || seq[edge] - seq[candidate] <= WINDOW;
    }

    private static int head(ArrayDeque<Integer> queue, boolean fifo) {
        return fifo ? queue.peekFirst() : queue.peekLast();
    }

    /** True when sequence number {@code a} comes before {@code b} in the order: older first, or newer first. */
    private static boolean preferred(long a, long b, boolean fifo) {
        return fifo ? a < b : a > b;
    }

    /** The voxel coordinates in the order of the leaves of the new node order, or the input when not indexed so. */
    private static int[] permuteLeafVoxelCoords(ESVTData data, int[] newPos) {
        var coords = data.leafVoxelCoords();
        if (coords == null || coords.length == 0) {
            return coords;
        }
        var nodes = data.nodes();
        int n = nodes.length;
        int leaves = 0;
        for (var node : nodes) {
            if (node.getChildMask() == 0) {
                leaves++;
            }
        }
        if (coords.length != 3 * leaves) {
            log.warn("leafVoxelCoords holds {} values for {} leaves; left as they are", coords.length, leaves);
            return coords;
        }
        var oldOfNew = new int[n];
        for (int i = 0; i < n; i++) {
            oldOfNew[newPos[i]] = i;
        }
        var ordinalOfOld = new int[n];
        int ordinal = 0;
        for (int i = 0; i < n; i++) {
            ordinalOfOld[i] = nodes[i].getChildMask() == 0 ? ordinal++ : -1;
        }
        var permuted = new int[coords.length];
        int next = 0;
        for (int j = 0; j < n; j++) {
            int ord = ordinalOfOld[oldOfNew[j]];
            if (ord >= 0) {
                System.arraycopy(coords, 3 * ord, permuted, 3 * next, 3);
                next++;
            }
        }
        return permuted;
    }

    /** The child block of every node, or null when the nodes are not a tree rooted at node 0. */
    private static Blocks blocksOf(ESVTData data) {
        var nodes = data.nodes();
        var farPointers = data.farPointers();
        int n = nodes.length;
        var start = new int[n];
        var size = new int[n];
        var covered = new boolean[n];
        covered[0] = true;
        for (int i = 0; i < n; i++) {
            var node = nodes[i];
            int mask = node.getChildMask();
            if (mask == 0) {
                continue;
            }
            int count = Integer.bitCount(mask);
            long offset = node.getChildPtr();
            if (node.isFar()) {
                if (farPointers == null || offset >= farPointers.length) {
                    return null;
                }
                offset = farPointers[(int) offset];
            }
            long first = i + offset;
            if (first < 1 || first + count > n) {
                return null;
            }
            for (int k = 0; k < count; k++) {
                if (covered[(int) first + k]) {
                    return null;
                }
                covered[(int) first + k] = true;
            }
            start[i] = (int) first;
            size[i] = count;
        }
        for (boolean c : covered) {
            if (!c) {
                return null;
            }
        }
        // Every node has one parent; a cycle apart from node 0 would still pass, so walk down from the root
        var stack = new ArrayDeque<Integer>();
        stack.push(0);
        int reached = 0;
        while (!stack.isEmpty()) {
            int node = stack.pop();
            reached++;
            for (int k = 0; k < size[node]; k++) {
                stack.push(start[node] + k);
            }
        }
        return reached == n ? new Blocks(start, size) : null;
    }

    /**
     * True when {@code b} is {@code a} or has the same nodes in the same order (the same two descriptors each) and the
     * same far-pointer table.
     */
    public static boolean sameLayout(ESVTData a, ESVTData b) {
        if (a == b) {
            return true;
        }
        var x = a.nodes();
        var y = b.nodes();
        if (x.length != y.length || !java.util.Arrays.equals(a.farPointers(), b.farPointers())) {
            return false;
        }
        for (int i = 0; i < x.length; i++) {
            if (x[i].getChildDescriptor() != y[i].getChildDescriptor()
                || x[i].getContourDescriptor() != y[i].getContourDescriptor()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Why {@link #relayout} returns {@code data} itself, for a reader of a report: fewer than two nodes, pointers that
     * do not form a tree, or (a tree that no order of blocks fits) a far-pointer table that would need more entries
     * than the 15 bit index holds.
     */
    public static String whyUnchanged(ESVTData data) {
        if (data.nodes().length < 2) {
            return "fewer than two nodes";
        }
        if (blocksOf(data) == null) {
            return "the pointers do not form a tree";
        }
        return "the far-pointer table would need more than " + MAX_FAR_ENTRIES + " entries";
    }

    /** True when the nodes are a tree rooted at node 0 whose pointers all resolve: what {@link #relayout} needs. */
    public static boolean isTree(ESVTData data) {
        return data.nodes().length == 0 || blocksOf(data) != null;
    }

    /**
     * The number of child blocks that cross a boundary of {@code lineNodes} nodes, counting the block of node 0's
     * children too. The array is taken to start on a line boundary. A tree that is not a tree has none counted.
     */
    public static int blocksStraddling(ESVTData data, int lineNodes) {
        if (data.nodes().length == 0) {
            return 0;
        }
        var blocks = blocksOf(data);
        if (blocks == null) {
            return 0;
        }
        int straddling = 0;
        for (int i = 0; i < blocks.size.length; i++) {
            if (blocks.size[i] > 0 && blocks.start[i] / lineNodes != (blocks.start[i] + blocks.size[i] - 1) / lineNodes) {
                straddling++;
            }
        }
        return straddling;
    }

    /**
     * The mean number of distinct lines of {@code lineNodes} nodes that a warp of {@code warpSize} neighbouring nodes
     * of one level lies in. Neighbours are the nodes of one depth in depth-first slot order, which is the order of
     * the space-filling curve, so consecutive ones are what the lanes of a warp of coherent rays reach at one step.
     * The last group of a level may be shorter. Lower is better; a layout that keeps a level together approaches
     * {@code warpSize / lineNodes}. A tree that is not a tree gives 0.
     */
    public static double meanWarpLines(ESVTData data, int lineNodes, int warpSize) {
        if (data.nodes().length == 0) {
            return 0;
        }
        var blocks = blocksOf(data);
        if (blocks == null) {
            return 0;
        }
        // Positions of the nodes of each depth, in depth-first slot order
        var stack = new ArrayDeque<int[]>();
        stack.push(new int[] { 0, 0 });
        var perLevel = new java.util.ArrayList<java.util.ArrayList<Integer>>();
        while (!stack.isEmpty()) {
            var item = stack.pop();
            int node = item[0];
            int depth = item[1];
            while (perLevel.size() <= depth) {
                perLevel.add(new java.util.ArrayList<>());
            }
            perLevel.get(depth).add(node);
            for (int k = blocks.size[node] - 1; k >= 0; k--) {
                stack.push(new int[] { blocks.start[node] + k, depth + 1 });
            }
        }
        long total = 0;
        long groups = 0;
        for (var level : perLevel) {
            for (int from = 0; from < level.size(); from += warpSize) {
                int to = Math.min(from + warpSize, level.size());
                var seen = new java.util.HashSet<Integer>();
                for (int i = from; i < to; i++) {
                    seen.add(level.get(i) / lineNodes);
                }
                total += seen.size();
                groups++;
            }
        }
        return groups == 0 ? 0 : (double) total / groups;
    }
}
