// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.Arrays;
import java.util.Locale;

/**
 * How much work one build of {@link MeshSolids} may do, counted and not timed, so that the same mesh is over it or
 * within it on every machine. A mesh of triangles that cross one another all over is cut into pieces by the hundred
 * thousand; its build stops here and the mesh is answered as open sheets.
 * <p>
 * Pieces are what cutting keeps in memory: each place a triangle is found to be cut, and each triangle made of it.
 * Steps are the turns of every loop that a mesh can make long: pairs of triangles compared, walks over a plane's
 * triangles, corners tried against a side, crossings of a line, and the weighing of regions.
 */
class Budget {

    /** Allowed whatever the size of the mesh, so that a small mesh is not held to a few triangles' worth of work. */
    static final long PIECE_FLOOR = 8_192;
    static final long PIECES_PER_TRIANGLE = 64;
    /**
     * The most pieces any mesh is allowed, since they are what fills the heap: a piece takes about a quarter of a
     * kilobyte while the mesh is built, so this many take about 1 GB. A build also needs some kilobytes of heap for each
     * triangle, whatever it is cut into.
     */
    static final long PIECE_CEILING = 4_000_000;
    static final long STEP_FLOOR = 2_000_000;
    static final long STEPS_PER_TRIANGLE = 4_000;
    /**
     * How often, for each piece allowed, a triangle may be noted as covering a piece. Pieces in one plane under many
     * triangles are few and are each noted once for every triangle over it.
     */
    static final long COVERINGS_PER_PIECE = 4;

    /**
     * What a build keeps in lists that grow with its work and are not pieces. Without a cap only the steps bound them. A
     * large mesh lists more than a small one, so each cap is a flat part and a part for each triangle, as the budgets of
     * pieces and steps are. The sizes of an entry are estimates.
     */
    enum Listed {
        /** Pairs of corners alike enough to be made one, listed at one matching: about 40 bytes each. */
        PAIRS(8_000_000, 16),
        /** Corners noted as cutting a side, over all matchings: about 64 bytes each, twice that for a while. */
        CUTS(4_000_000, 4),
        /**
         * Corners beyond three in the rings of one set of triangles. Each is a triangle more when the ring is filled, at
         * up to about half a kilobyte.
         */
        CORNERS(1_000_000, 6),
        /**
         * Regions with depth found from the regions covered an even number of times: about 50 bytes each. A large
         * building that is welded to itself lists some tens of them for each triangle.
         */
        REACHES(4_000_000, 32),
        /** Bodies found to lie in other bodies, over all bodies: about 10 bytes each. */
        HOLDERS(8_000_000, 32),
        /** Triangles of one body listed as near one triangle of another, and then let go: 4 bytes each. */
        TOUCHES(4_000_000, 1);

        private final long flat;
        private final long perTriangle;

        Listed(long flat, long perTriangle) {
            this.flat = flat;
            this.perTriangle = perTriangle;
        }
    }

    private final long pieceLimit;
    private final long stepLimit;
    private long       pieces;
    private long       steps;
    private long       coverings;
    private final long[] listLimit = new long[Listed.values().length];
    private final long[] listed    = new long[Listed.values().length];

    Budget(long pieceLimit, long stepLimit) {
        this.pieceLimit = pieceLimit;
        this.stepLimit = stepLimit;
        for (var what : Listed.values()) {
            listLimit[what.ordinal()] = what.flat;
        }
    }

    /** Hold one of the lists to less than its ceiling. */
    Budget limit(Listed what, long limit) {
        listLimit[what.ordinal()] = limit;
        return this;
    }

    static Budget forTriangles(int triangles) {
        var budget = new Budget(Math.min(PIECE_CEILING, PIECE_FLOOR + PIECES_PER_TRIANGLE * triangles),
                                STEP_FLOOR + STEPS_PER_TRIANGLE * triangles);
        for (var what : Listed.values()) {
            budget.limit(what, what.flat + what.perTriangle * triangles);
        }
        return budget;
    }

    /** A budget with the same limits and nothing of it spent. */
    Budget again() {
        var again = new Budget(pieceLimit, stepLimit);
        System.arraycopy(listLimit, 0, again.listLimit, 0, listLimit.length);
        return again;
    }

    /** One of the lists is about to hold {@code size} entries. */
    void list(Listed what, long size) {
        var at = what.ordinal();
        if (size > listLimit[at]) {
            throw new Exhausted(what.name().toLowerCase(Locale.ROOT), listLimit[at]);
        }
        listed[at] = Math.max(listed[at], size);
    }

    /** The most one of the lists has held. */
    long listed(Listed what) {
        return listed[what.ordinal()];
    }

    long limitOf(Listed what) {
        return listLimit[what.ordinal()];
    }

    void piece() {
        if (++pieces > pieceLimit) {
            throw new Exhausted("pieces", pieceLimit);
        }
    }

    void covering() {
        if (++coverings > coveringLimit()) {
            throw new Exhausted("coverings", coveringLimit());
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

    long coveringLimit() {
        return pieceLimit > Long.MAX_VALUE / COVERINGS_PER_PIECE ? Long.MAX_VALUE : COVERINGS_PER_PIECE * pieceLimit;
    }

    long coverings() {
        return coverings;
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
        return "pieces " + pieces + " of " + pieceLimit + ", steps " + steps + " of " + stepLimit + ", coverings "
               + coverings + " of " + coveringLimit() + ", listed " + Arrays.toString(listed);
    }

    /** Thrown to leave a build that is over its budget; it carries no stack trace, being no fault. */
    static final class Exhausted extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private Exhausted(String what, long limit) {
            super("over " + limit + " " + what, null, false, false);
        }
    }
}
