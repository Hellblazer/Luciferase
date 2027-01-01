// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

/**
 * How much work one build of {@link MeshSolids} may do, counted and not timed, so that the same mesh is over it or
 * within it on every machine. A mesh of triangles that cross one another all over is cut into pieces by the hundred
 * thousand; its build stops here and the mesh is answered as open sheets.
 * <p>
 * Pieces are what cutting keeps in memory: each place a triangle is found to be cut, and each triangle made of it.
 * Steps are the turns of every loop that a mesh can make long: pairs of triangles compared, walks over a plane's
 * triangles, corners tried against a side, crossings of a line, and the weighing of regions.
 */
final class Budget {

    /** Allowed whatever the size of the mesh, so that a small mesh is not held to a few triangles' worth of work. */
    static final long PIECE_FLOOR = 8_192;
    static final long PIECES_PER_TRIANGLE = 64;
    static final long STEP_FLOOR = 2_000_000;
    static final long STEPS_PER_TRIANGLE = 4_000;

    private final long pieceLimit;
    private final long stepLimit;
    private long       pieces;
    private long       steps;

    Budget(long pieceLimit, long stepLimit) {
        this.pieceLimit = pieceLimit;
        this.stepLimit = stepLimit;
    }

    static Budget forTriangles(int triangles) {
        return new Budget(PIECE_FLOOR + PIECES_PER_TRIANGLE * triangles, STEP_FLOOR + STEPS_PER_TRIANGLE * triangles);
    }

    /** A budget with the same limits and nothing of it spent. */
    Budget again() {
        return new Budget(pieceLimit, stepLimit);
    }

    void piece() {
        if (++pieces > pieceLimit) {
            throw new Exhausted("pieces", pieceLimit);
        }
    }

    void step() {
        steps(1);
    }

    void steps(long more) {
        if ((steps += more) > stepLimit) {
            throw new Exhausted("steps", stepLimit);
        }
    }

    long pieceLimit() {
        return pieceLimit;
    }

    long stepLimit() {
        return stepLimit;
    }

    long pieces() {
        return pieces;
    }

    long steps() {
        return steps;
    }

    @Override
    public String toString() {
        return "pieces " + pieces + " of " + pieceLimit + ", steps " + steps + " of " + stepLimit;
    }

    /** Thrown to leave a build that is over its budget; it carries no stack trace, being no fault. */
    static final class Exhausted extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private Exhausted(String what, long limit) {
            super("over " + limit + " " + what, null, false, false);
        }
    }
}
