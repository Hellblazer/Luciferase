// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import java.util.List;

/**
 * Observes the decisions {@link ESVTTraversal} takes on one ray, in the order it takes them. Set with
 * {@link ESVTTraversal#setTraversalSink}; with none set the traversal does nothing more than a null test.
 * <p>
 * The child tests are Moller-Trumbore ray-tetrahedron intersections, and the only box test is the unit cube at the root.
 * Neither the traversal nor the kernel culls by the ray's {@code tMin}/{@code tMax}, so there is no out-of-range reason.
 */
@FunctionalInterface
public interface ESVTTraversalSink {

    enum Event {
        /** There are no nodes, or the root index is outside them. */
        TREE_EMPTY,
        /** The root has neither a child nor a leaf. */
        ROOT_INVALID,
        /** The ray does not cross the unit cube. */
        RAY_MISSED_CUBE,
        /** The ray started far from the cube and was moved along itself; {@code tEntry} is the distance moved. */
        RAY_REORIGINED,
        /** A node is expanded: its eight child slots are tested and the ones the ray crosses are ordered by entry. */
        NODE_ENTERED,
        /** The traversal came back to a node to visit the rest of its ordered children. */
        NODE_RESUMED,
        /** A node was descended into and has neither a child nor a leaf. */
        NODE_SKIPPED_NO_CHILDREN,
        /** The traversal descends into an internal child. */
        CHILD_ENTERED,
        /** A leaf the ray meets, nearer than any before: the hit so far. The last one is the result. */
        CHILD_HIT,
        /** The slot has no child. */
        CHILD_SKIPPED_EMPTY,
        /** The ray does not cross the child's tetrahedron (or crosses it only behind its origin). */
        CHILD_SKIPPED_TETRAHEDRON_MISS,
        /** The ray crosses the leaf but not the contour slab inside it. */
        CHILD_SKIPPED_CONTOUR_MISS,
        /** The child starts at or beyond the best hit, as do all the children ordered after it. */
        CHILD_SKIPPED_PRUNED,
        /** A leaf the ray meets, but no nearer than the best hit. */
        CHILD_SKIPPED_NOT_CLOSER,
        /** The traversal gave up after its iteration limit. */
        ITERATION_LIMIT
    }

    /**
     * One decision.
     *
     * @param nodeIndex      the node, or the parent of the child the event is about; -1 when there is none
     * @param level          the node's depth below node 0
     * @param childMask      the node's child mask
     * @param leafMask       the node's leaf mask
     * @param childSlot      the child slot (0-7) of a CHILD event, else -1
     * @param childNodeIndex the child's node index, else -1
     * @param tetType        the tetrahedron type of the child (CHILD events) or of the node
     * @param tEntry         distance along the ray as given to where it enters; for CHILD_HIT and
     *                       CHILD_SKIPPED_NOT_CLOSER, to the hit; for RAY_REORIGINED, the distance the ray was moved;
     *                       or null
     * @param tExit          distance to where it leaves, or null
     * @param cellMin        the minimum corner of the cube that node {@code nodeIndex}'s tetrahedron spans, or null
     *                       when there is no node
     * @param cellSize       that cube's edge, or null: 2 to the minus {@code level}, except under a cube root (type 6),
     *                       whose six children span the unit cube as it does, so there it is 2 to the minus
     *                       {@code level - 1}
     */
    record Step(Event event, int nodeIndex, int level, int childMask, int leafMask, int childSlot, int childNodeIndex,
                int tetType, Float tEntry, Float tExit, List<Float> cellMin, Float cellSize) {
    }

    void step(Step step);
}
