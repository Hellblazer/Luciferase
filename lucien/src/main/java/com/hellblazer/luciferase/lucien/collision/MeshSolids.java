// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.util.Arrays;

/**
 * What a triangle mesh encloses, worked out from its triangles alone: whether a point is in something solid, and how far
 * it is from the nearest triangle. The mesh need not be closed, turned one way or free of doubled, crossing or unwelded
 * triangles.
 * <p>
 * The build is held to a budget of counted work. A mesh that is over it, which takes triangles crossing one another all
 * over, is answered as open sheets: nothing is inside it, and distances are as ever. That is logged, and
 * {@link #fallback()} says so. No finite mesh makes the build throw.
 * <p>
 * Immutable once built, and may be asked from many threads. It stands beside {@link MeshShape} and changes nothing of how
 * a mesh collides.
 */
public final class MeshSolids {

    /** Why a mesh is answered as open sheets, or that it is not. */
    public enum Fallback {
        /** It is not: its solids were worked out. */
        NONE,
        /** Its build was over the budget. */
        OVER_BUDGET,
        /** Its build failed, which is a defect. */
        FAULT
    }

    private static final Logger log = LoggerFactory.getLogger(MeshSolids.class);

    private final Fallback   fallback;
    private final Cells      cells;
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
        fallback = why;
        cells = built;
        if (built == null) {
            solids = new int[0];
            within = new int[0][];
            hollows = new Boxes[0];
            reach = null;
            return;
        }
        var bodies = built.bodies;
        var found = new IntList();
        var holes = new IntList[bodies.size()];
        for (var b = 0; b < bodies.size(); b++) {
            holes[b] = new IntList();
        }
        for (var b = 0; b < bodies.size(); b++) {
            var body = bodies.get(b);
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
        hollows = new Boxes[bodies.size()];
        var from = new double[solids.length][];
        var to = new double[solids.length][];
        for (var i = 0; i < solids.length; i++) {
            var b = solids[i];
            from[i] = bodies.get(b).low;
            to[i] = bodies.get(b).high;
            bodies.get(b).ready();
            var held = within[b];
            if (held.length == 0) {
                continue;
            }
            var lows = new double[held.length][];
            var highs = new double[held.length][];
            for (var h = 0; h < held.length; h++) {
                var hole = bodies.get(held[h]);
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
            var body = cells.bodies.get(b);
            var r = body.region(p);
            if (r == body.outer || !cells.solid(b, r)) {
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
            var hole = cells.bodies.get(within[b][near.get(x)]);
            if (hole.region(p) != hole.outer) {
                return true;
            }
        }
        return false;
    }

    /**
     * The distance from a point to the nearest triangle of the mesh as given; infinite for a mesh with none. Outside every
     * solid this is the distance to the mesh. Inside one it is no more than the way out, and may be less.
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
