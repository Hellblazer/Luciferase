// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.util.Arrays;

/**
 * What a triangle mesh encloses, worked out from its triangles alone: whether a point is in something solid, how many
 * solids there are, and how far the point is from the nearest triangle. The mesh need not be closed or turned one way.
 * Doubled, crossing and unwelded triangles are accepted, and some give wrong answers: see below. A hole the shape of
 * one triangle is filled, however large.
 * <p>
 * Nothing is welded. Corners on open sides are matched where they are within 2 float steps, measured at the length of
 * the longest side there or at the size of the coordinates, whichever is coarser: a box 1,000 units wide with one face
 * set 0.00024 off reads as closed.
 * <p>
 * <b>Known wrong answers.</b> All come with {@link Fallback#NONE}. The counts are from test meshes built to find
 * faults, not from real content.
 * <ul>
 * <li>Corners further apart than that are not matched, and the mesh often reads empty: 1,485 of 1,600 noisy buildings
 * with unshared corners moved 2 or 4 steps are wrong somewhere, and a box cut face by face and moved 2 to 6 steps
 * nearly always reads empty at its centre.</li>
 * <li>A solid given twice, cut into triangles two different ways, can read air inside: 10% of copies exactly on each
 * other, 31% at 1 to 4 steps apart, 75% at 5 to 24. Two identical copies read solid.</li>
 * <li>A closed part inside another reads as a hollow, whichever way its triangles face, also where it touches the outer
 * surface from inside: a crate modelled inside a solid block is air. Random overlapping boxes are wrong in 10% of sets
 * when one may lie inside another, and in none when none does.</li>
 * <li>Crates flush against the walls of a hollow room and against one another can be read partly as the room's
 * air.</li>
 * <li>A wall shared by two cells and given once can leave enclosed cells reading air: wrong somewhere in half to all of
 * the meshes of four such families.</li>
 * <li>Walls that cross, or boxes that share an edge, can leave places wrong: 2%, 27% and 77% of meshes with 6, 10 and
 * 16 crossing walls on one grid, and 17% with 30 boxes round one edge.</li>
 * <li>A part closed only by a neighbour's face, such as a five-faced lean-to on a box or against a wall inside a room,
 * nearly always reads empty.</li>
 * <li>A hole bigger than one triangle is not filled: with two triangles missing, 16 of 36 test buildings are
 * wrong.</li>
 * <li>One stray triangle on an edge of a box with a wide opening makes it read solid, where without it the box reads
 * air.</li>
 * <li>A hollow with walls 1 or 2 float steps thick usually reads solid through its whole cavity, and at 3 or 4 steps
 * often does. Nested float spheres with an unclosed seam do so with thicker walls too.</li>
 * <li>A slab 2 float steps thick reads solid at 95% of inside points with exact corners, and at 12% with corners moved
 * one step.</li>
 * <li>A sphere built from float angles can read empty: of 855, 375 read solid centred at the origin, 412 resting on it,
 * 835 at (10, 10, 10). With the angle summed step by step, 875 of 1,116 read empty.</li>
 * <li>A slit beside a far corner can read as shut: up to 1.5% of the side with a corner 100,000 side-lengths away, 25%
 * at 10 million. A 0.015 gap at the end of a bar 1 wide and 100,000 long reads shut.</li>
 * <li>Tetrahedra with very far corners, thin slabs with very far rim corners, and beams split by their two faces in
 * float can read empty.</li>
 * <li>The answer can depend on triangle order: 2% of test meshes answer differently in two orders. On a few thin slabs,
 * order takes the answer from solid everywhere to solid nowhere.</li>
 * </ul>
 * <p>
 * <b>Reported, or thrown.</b> The build is held to a budget of counted work, which grows with the number of triangles.
 * A build that is over it is made again on a second budget of the same size, this time taking out what is whole once
 * corners are matched before any side is cut. A mesh over that too is answered as open sheets: nothing is inside it,
 * and distances are as ever. That is logged, and {@link #fallback()} says so. Meshes whose triangles cross one another
 * all over end up there, as do solids nested some hundreds deep and meshes that fill one of the build's lists. A noisy
 * building need not: many that are read wrongly are answered with {@link Fallback#NONE}. A hostile mesh can take long
 * before it is given up: 93 s for 100,000 triangles on one laptop. A corner or a point asked about that is not finite
 * throws {@code IllegalArgumentException}.
 * <p>
 * No finite mesh makes the build throw, given the heap. The pieces a build cuts and the lists it makes as it works are
 * capped ({@code Budget}). With the pieces at their ceiling and every list at its cap they come to about 2.6 GB, and
 * about 6 KB more for each triangle of the mesh, by estimates of what an entry takes; they are not all held at once.
 * The triangles themselves and what is built on them take some kilobytes each besides. A build can use about 2 GB: a
 * lattice of 49,669 triangles runs out of a 512 MB heap. An {@code OutOfMemoryError} is not caught.
 * <p>
 * Immutable once built, and may be asked from many threads. It stands beside {@link MeshShape} and changes nothing of
 * how a mesh collides.
 */
public final class MeshSolids {

    /** Why a mesh is answered as open sheets, or that it is not. */
    public enum Fallback {
        /** It is not: its solids were worked out. */
        NONE,
        /**
         * Its build was over the budget, and the whole mesh is answered as open sheets; or finding out whether some
         * region of it holds anything was, and that region alone is taken to hold nothing, the rest being answered.
         * {@link #solids()} tells the two apart only where the rest has a solid.
         */
        OVER_BUDGET,
        /** Its build failed, which is a defect. */
        FAULT
    }

    private static final Logger log = LoggerFactory.getLogger(MeshSolids.class);

    private final Fallback   fallback;
    /** The bodies asked about, the solid ones and the hollows in them; nothing else of the build is kept. */
    private final Body[]     bodies;
    /** By solid body: which of its regions are solid. */
    private final boolean[][] solidIn;
    /** The solid bodies, each by its box. */
    private final int[]      solids;
    private final Boxes      reach;
    /** By body: the hollows in it, and a search over their boxes, or nothing for a body with none. */
    private final int[][]    within;
    private final Boxes[]    hollows;
    /** The triangles as given, nine doubles each, and a search over them. */
    private final double[][] given;
    private final Boxes      nearby;

    /**
     * The mesh cut into bodies. A build that runs out of its budget is made once more, on a second budget of the same
     * size, with what is whole after corners are matched taken out before any side is cut. Only a mesh that the first
     * way cannot finish is answered by the second, so the second way changes no other answer.
     */
    private static Cells cells(double[][] vertices, int[][] faces, Budget budget) {
        try {
            return new Cells(vertices, faces, budget, false);
        } catch (Budget.Exhausted e) {
            return new Cells(vertices, faces, budget.again(), true);
        }
    }

    private MeshSolids(double[][] vertices, int[][] faces, Budget budget) {
        given = new double[faces.length][9];
        var low = new double[faces.length][3];
        var high = new double[faces.length][3];
        for (var i = 0; i < faces.length; i++) {
            for (var k = 0; k < 3; k++) {
                System.arraycopy(vertices[faces[i][k]], 0, given[i], 3 * k, 3);
            }
            Tris.box(given[i], low[i], high[i]);
        }
        nearby = new Boxes(low, high);

        Cells built = null;
        var why = Fallback.NONE;
        try {
            built = cells(vertices, faces, budget);
        } catch (Budget.Exhausted e) {
            why = Fallback.OVER_BUDGET;
            log.warn("Mesh of {} triangles is {}: taken as open sheets, with nothing inside it", faces.length,
                     e.getMessage());
        } catch (RuntimeException | StackOverflowError e) {
            why = Fallback.FAULT;
            log.error("Solids of a mesh of {} triangles could not be worked out: taken as open sheets", faces.length, e);
        }
        if (built != null && built.gaveUp) {
            why = Fallback.OVER_BUDGET;
            log.warn("Mesh of {} triangles has a region too large and too thin to be looked through: taken to hold nothing",
                     faces.length);
        }
        fallback = why;
        if (built == null) {
            bodies = new Body[0];
            solidIn = new boolean[0][];
            solids = new int[0];
            within = new int[0][];
            hollows = new Boxes[0];
            reach = null;
            return;
        }
        var all = built.bodies;
        bodies = new Body[all.size()];
        solidIn = new boolean[all.size()][];
        var found = new IntList();
        var holes = new IntList[all.size()];
        for (var b = 0; b < all.size(); b++) {
            holes[b] = new IntList();
        }
        for (var b = 0; b < all.size(); b++) {
            var body = all.get(b);
            if (built.hollow[b] && body.hollow()) {
                continue;
            }
            if (built.hollow[b]) {
                for (var holder : built.holders[b]) {
                    holes[holder].add(b);
                }
            }
            for (var r = 0; r < body.regions; r++) {
                if (r != body.outer && !body.thin[r] && built.solid(b, r)) {
                    found.add(b);
                    break;
                }
            }
        }
        solids = found.toArray();
        within = Arrays.stream(holes).map(IntList::toArray).toArray(int[][]::new);
        hollows = new Boxes[all.size()];
        var from = new double[solids.length][];
        var to = new double[solids.length][];
        for (var i = 0; i < solids.length; i++) {
            var b = solids[i];
            bodies[b] = all.get(b);
            bodies[b].ready();
            from[i] = bodies[b].low;
            to[i] = bodies[b].high;
            solidIn[b] = new boolean[bodies[b].regions];
            for (var r = 0; r < bodies[b].regions; r++) {
                solidIn[b][r] = built.solid(b, r);
            }
            var held = within[b];
            if (held.length == 0) {
                continue;
            }
            var lows = new double[held.length][];
            var highs = new double[held.length][];
            for (var h = 0; h < held.length; h++) {
                var hole = all.get(held[h]);
                bodies[held[h]] = hole;
                hole.ready();
                lows[h] = hole.low;
                highs[h] = hole.high;
            }
            hollows[b] = new Boxes(lows, highs);
        }
        reach = new Boxes(from, to);
    }

    /**
     * Work out what a mesh encloses.
     *
     * @throws IllegalArgumentException if a corner of the mesh is not finite
     */
    public static MeshSolids of(TriangleMeshData mesh) {
        return of(mesh, Budget.forTriangles(mesh.getTriangleCount()));
    }

    static MeshSolids of(TriangleMeshData mesh, Budget budget) {
        var vertices = new double[mesh.getVertexCount()][];
        for (var i = 0; i < vertices.length; i++) {
            var p = mesh.getVertex(i);
            if (!Float.isFinite(p.x) || !Float.isFinite(p.y) || !Float.isFinite(p.z)) {
                throw new IllegalArgumentException("corner " + i + " is not finite: " + p);
            }
            vertices[i] = new double[] { p.x, p.y, p.z };
        }
        var faces = new int[mesh.getTriangleCount()][];
        for (var i = 0; i < faces.length; i++) {
            var t = mesh.getTriangle(i);
            faces[i] = new int[] { t.v0, t.v1, t.v2 };
        }
        return new MeshSolids(vertices, faces, budget);
    }

    /** Whether the mesh's solids were worked out, and if not why. */
    public Fallback fallback() {
        return fallback;
    }

    /** How many closed bodies of the mesh hold something solid. */
    public int solids() {
        return solids.length;
    }

    /**
     * Whether a point is in something solid. Undefined within the rounding of the mesh's corners of its surface.
     *
     * @throws IllegalArgumentException if the point is not finite
     */
    public boolean inside(Point3d point) {
        var p = finite(point);
        if (solids.length == 0) {
            return false;
        }
        var near = new IntList();
        reach.meeting(p, p, near::add);
        for (var x = 0; x < near.size(); x++) {
            var b = solids[near.get(x)];
            var body = bodies[b];
            var r = body.region(p);
            if (r == body.outer || !solidIn[b][r]) {
                continue;
            }
            if (!inHollow(b, p)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the point is in one of the hollows of a body. */
    private boolean inHollow(int b, double[] p) {
        if (hollows[b] == null) {
            return false;
        }
        var near = new IntList();
        hollows[b].meeting(p, p, near::add);
        for (var x = 0; x < near.size(); x++) {
            var hole = bodies[within[b][near.get(x)]];
            if (hole.region(p) != hole.outer) {
                return true;
            }
        }
        return false;
    }

    /**
     * The distance from a point to the nearest triangle of the mesh as given; infinite for a mesh with none. Outside every
     * solid this is the distance to the mesh. Inside one it is no more than the way out, and may be less.
     * <p>
     * It is worked out in doubles, triangle by triangle, and the least is answered. What one triangle's distance is
     * wrong by goes with the size of the coordinates, not of the distance: no more than 16 last places of the largest
     * among the point's and the triangle's, or 1e-12 of the triangle's shortest side where that is more. The second is
     * for a triangle so near a line, its two shortest sides within 1e-12 radian of it, that it is answered by its sides
     * alone. The answer is wrong by no more than the largest of these figures over the triangles that come near: the
     * nearest, and any that passes farther than it by less than their two figures together. So one triangle with
     * corners far off can make the answer wrong by units or more wherever it passes about as near as the nearest does,
     * however small the nearest is. The figures are measured, not proved. From some 1e154 off, the square of the
     * distance overflows and it is infinite.
     *
     * @throws IllegalArgumentException if the point is not finite
     */
    public double distance(Point3d point) {
        var p = finite(point);
        var q = new double[3];
        var found = nearby.nearest(p, Double.POSITIVE_INFINITY, i -> {
            Tris.closest(p, given[i], q);
            return Math.sqrt(Tris.distance2(p, q));
        });
        if (found < 0) {
            return Double.POSITIVE_INFINITY;
        }
        Tris.closest(p, given[found], q);
        return Math.sqrt(Tris.distance2(p, q));
    }

    private static double[] finite(Point3d p) {
        if (!Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
            throw new IllegalArgumentException("point is not finite: " + p);
        }
        return new double[] { p.x, p.y, p.z };
    }
}
