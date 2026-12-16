/**
 * Copyright (C) 2009-2023 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.sentry;

import com.hellblazer.luciferase.common.IdentitySet;
import com.hellblazer.luciferase.geometry.Geometry;

import javax.vecmath.Tuple3f;
import java.util.*;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.hellblazer.sentry.V.*;

/**
 * A Delaunay tetrahedralization. This implementation is optimized for Luciferase, not for any other particular use. As
 * such, it is based on floats, not doubles - although predicates are evaluated with doubles to ensure nothing horrible
 * blows up. The "Big Tetrahedron" that defines the maximum extent of the universe for this tetrahedralization has its
 * four corners at (-1, 1, -1), (1, 1, 1), (1, -1, -1) and (-1, -1, 1) &times; {@code SCALE}, where {@code SCALE} is
 * 2<sup>24</sup> (16,777,216), so tracked points must lie inside a tetrahedron inscribed in the cube
 * [-2<sup>24</sup>, +2<sup>24</sup>] on each axis. The inSphere predicate is evaluated through {@code Vertex.inSphere}, which calls
 * {@code GeometryAdaptive.inSphereAdaptive}: a fast double-precision determinant, with a fall back to
 * {@code Geometry.inSphere} (the exact version) when the fast result is within a computed error bound. The vertex
 * coordinates are floats, so the mesh is built from float-rounded positions. For the purposes of kinetic point
 * tracking that is sufficient.
 * <p>
 * We are largely concerned with the topology of the tracked points, and their relative location, not the precise form
 * of the mesh that encodes the topology. Because we throw the tetrahedra away on every rebuild, there's really little
 * need for an index and so random walk is used. It is assumed that the vast majority, if not damn near entirety of
 * operations concerning the Grid and its tracked components and topology will be operating with a vertex after the
 * tetrahedralization has occurred. Consequently, operations on Vertex and Tetrahedron are the de facto operation
 * origination rather at the Grid level.
 *
 * @author <a href="mailto:hal.hildebrand@gmail.com">Hal Hildebrand</a>
 */
public class Grid implements Iterable<Vertex> {

    /**
     * Canonical enumeration of the vertex ordinals
     */
    public static final    V[]      VERTICES     = { A, B, C, D };
    public static final    Vertex[] FOUR_CORNERS = new Vertex[4];
    /**
     * A pre-built table of all the permutations of remaining faces to check in location.
     */
    protected static final V[][][]  ORDER        = new V[][][] {
    { { B, C, D }, { C, B, D }, { C, D, B }, { B, D, C }, { D, B, C }, { D, C, B } },

    { { A, C, D }, { C, A, D }, { C, D, A }, { A, D, C }, { D, A, C }, { D, C, A } },

    { { B, A, D }, { A, B, D }, { A, D, B }, { B, D, A }, { D, B, A }, { D, A, B } },

    { { B, C, A }, { C, B, A }, { C, A, B }, { B, A, C }, { A, B, C }, { A, C, B } } };
    /**
     * Scale of the universe
     */
    private static final   float    SCALE        = (float) Math.pow(2, 24);

    static {
        FOUR_CORNERS[0] = new Vertex(-1, 1, -1, SCALE);
        FOUR_CORNERS[1] = new Vertex(1, 1, 1, SCALE);
        FOUR_CORNERS[2] = new Vertex(1, -1, -1, SCALE);
        FOUR_CORNERS[3] = new Vertex(-1, -1, 1, SCALE);
    }

    /**
     * The four corners of the maximally bounding tetrahedron
     */
    protected final Vertex[] fourCorners;
    /**
     * A representative vertex used for tetrahedron traversal. In MutableGrid, this can be any valid vertex from the
     * vertices list.
     */
    protected       Vertex   head;
    /**
     * The number of points in this Grid
     */
    protected       int      size = 0;

    Grid(Vertex[] fourCorners) {
        this.fourCorners = fourCorners;
    }

    Grid(Vertex[] fourCorners, Vertex head) {
        this(fourCorners);
        this.head = head;
    }

    public static Vertex[] getFourCorners() {
        return FOUR_CORNERS;
    }

    /**
     * Construct a Tetrahedron which is set up to encompass the numerical span
     *
     * @return
     */
    public static Tetrahedron myOwnPrivateIdaho(Grid s) {
        Vertex[] U = new Vertex[4];
        int i = 0;
        for (Vertex v : s.extent()) {
            U[i++] = new Vertex(v);
        }
        return TetrahedronPoolContext.getAllocator().acquire(U[0], U[1], U[2], U[3]);
    }

    public boolean contains(Tuple3f point) {
        return Geometry.insideTetrahedron(point, fourCorners[0], fourCorners[1], fourCorners[2], fourCorners[3]);
    }

    /**
     * Answer the four corners of the universe
     *
     * @return
     */
    public Vertex[] extent() {
        return fourCorners;
    }

    @Override
    public Iterator<Vertex> iterator() {
        if (size == 0 || head == null) {
            return Collections.emptyIterator();
        }
        Set<Vertex> allVertices = new IdentitySet<>(size);
        Set<Tetrahedron> all = new IdentitySet<>(size);
        var stack = new Stack<Tetrahedron>();
        Tetrahedron start = head.getAdjacent();
        if (start != null) {
            stack.push(start);
            while (!stack.isEmpty()) {
                var next = stack.pop();
                if (all.add(next)) {
                    allVertices.addAll(Arrays.asList(next.getVertices()));
                    next.children(stack, all);
                }
            }
        }
        return allVertices.iterator();
    }

    /**
     * Locate the tetrahedron which contains the query point via a stochastic walk through the delaunay triangulation.
     * This location algorithm is a slight variation of the 3D jump and walk algorithm found in: "Fast randomized point
     * location without preprocessing in two- and three-dimensional Delaunay triangulations", Computational Geometry 12
     * (1999) 63-83.
     *
     * @param query  - the query point
     * @param start  - the starting tetrahedron
     * @param random - the source of entropy for the randomized algo
     * @return the Tetrahedron containing the query, or null if the query is outside the tetrahedralization.
     */
    public Tetrahedron locate(Tuple3f query, Tetrahedron start, Random random) {
        assert query != null;
        return start.locate(query, random);
    }

    public int size() {
        return size;
    }

    /**
     * Answer the stream of all vertices in this tetrahedralization
     *
     * @return
     */
    public Stream<Vertex> stream() {
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator(), Spliterator.ORDERED), false);
    }

    /**
     * Answer the set of all tetrahedrons in this tetrahedralization
     *
     * @return
     */
    public Set<Tetrahedron> tetrahedrons() {
        if (size == 0 || head == null) {
            return Collections.emptySet();
        }
        Set<Tetrahedron> all = new IdentitySet<>(size);
        var stack = new Stack<Tetrahedron>();
        Tetrahedron start = head.getAdjacent();
        if (start != null) {
            stack.push(start);
            while (!stack.isEmpty()) {
                var next = stack.pop();
                if (all.add(next)) {
                    next.children(stack, all);
                }
            }
        }
        return all;
    }

}
