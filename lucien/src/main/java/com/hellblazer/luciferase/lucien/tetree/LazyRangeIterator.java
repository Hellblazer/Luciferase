/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;


import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * The keys from one tetrahedron of a level to another, in the order of {@link TetreeKey#compareTo}, one at a time and
 * without building them beforehand. The walk is a descent from the six root tetrahedra that takes each cell's children
 * in key order and leaves out the subtrees outside the range, so its memory does not grow with the range.
 *
 * @author hal.hildebrand
 */
public class LazyRangeIterator implements Iterator<TetreeKey<? extends TetreeKey<?>>> {

    private static final Comparator<Tet> BY_KEY  = (a, b) -> compare(a.tmIndex(), b.tmIndex());
    private static final BigInteger      CEILING = BigInteger.valueOf(Long.MAX_VALUE);

    private final ArrayDeque<Tet> pending = new ArrayDeque<>();
    private final Tet[]           from;
    private final Tet[]           to;
    private final byte            level;
    private       Tet             following;
    private       long            remaining;

    /**
     * Create a lazy range iterator.
     *
     * @param startTet The first tetrahedron in the range
     * @param endTet The last tetrahedron in the range (inclusive)
     */
    public LazyRangeIterator(Tet startTet, Tet endTet) {
        Objects.requireNonNull(startTet, "Start tetrahedron cannot be null");
        Objects.requireNonNull(endTet, "End tetrahedron cannot be null");

        if (startTet.l != endTet.l) {
            throw new IllegalArgumentException("Start and end tetrahedra must be at the same level");
        }

        this.level = startTet.l;
        this.from = lineage(startTet);
        this.to = lineage(endTet);
        if (compare(startTet.tmIndex(), endTet.tmIndex()) > 0) {
            return;
        }
        if (level == 0) {
            following = startTet;
            remaining = 1;
            return;
        }
        var count = rank(to).subtract(rank(from)).add(BigInteger.ONE);
        remaining = count.min(CEILING).longValue();
        push(levelOne());
        following = descend();
    }

    @Override
    public boolean hasNext() {
        return following != null;
    }

    @Override
    public TetreeKey<? extends TetreeKey<?>> next() {
        if (following == null) {
            throw new NoSuchElementException("No more elements in range");
        }
        var result = following.tmIndex();
        following = descend();
        if (remaining != Long.MAX_VALUE) {
            remaining--;
        }
        return result;
    }

    /**
     * The number of keys still to come, without walking them; {@code Long.MAX_VALUE} when there are that many or more.
     */
    public long estimateSize() {
        return remaining;
    }

    /** The next tetrahedron of the range's level, or null when there is none. */
    private Tet descend() {
        for (var tet = pending.pollLast(); tet != null; tet = pending.pollLast()) {
            var key = tet.tmIndex();
            if (compare(key, from[tet.l - 1].tmIndex()) < 0 || compare(key, to[tet.l - 1].tmIndex()) > 0) {
                continue;
            }
            if (tet.l == level) {
                return tet;
            }
            push(children(tet));
        }
        return null;
    }

    /** The last pushed is the first taken. */
    private void push(List<Tet> ascending) {
        for (var i = ascending.size() - 1; i >= 0; i--) {
            pending.addLast(ascending.get(i));
        }
    }

    private static List<Tet> children(Tet tet) {
        var children = new ArrayList<Tet>(TetreeConnectivity.CHILDREN_PER_TET);
        for (var child = 0; child < TetreeConnectivity.CHILDREN_PER_TET; child++) {
            children.add(tet.child(child));
        }
        children.sort(BY_KEY);
        return children;
    }

    /** The children of the six roots. */
    private static List<Tet> levelOne() {
        var tets = new ArrayList<Tet>();
        for (var type = 0; type < 6; type++) {
            tets.addAll(children(Tet.rootTetrahedron((byte) type)));
        }
        tets.sort(BY_KEY);
        return tets;
    }

    /**
     * The tetrahedron's ancestors from level 1 down to itself. A key carries no minimum tet level, and a tetrahedron
     * under a pyramid has no parent there, so the walk is that of the plain tetrahedron of the same cell.
     */
    private static Tet[] lineage(Tet of) {
        var tet = of.withMinTetLevel(Tet.NO_TET_ANCESTOR);
        var lineage = new Tet[tet.l];
        for (var i = tet.l - 1; i >= 0; i--) {
            lineage[i] = i == tet.l - 1 ? tet : lineage[i + 1].parent();
        }
        return lineage;
    }

    /** How many tetrahedra of its level come before the one this lineage ends in. */
    private static BigInteger rank(Tet[] lineage) {
        var rank = BigInteger.ZERO;
        for (var i = 0; i < lineage.length; i++) {
            var siblings = i == 0 ? levelOne() : children(lineage[i - 1]);
            var index = 0;
            while (compare(siblings.get(index).tmIndex(), lineage[i].tmIndex()) != 0) {
                index++;
            }
            rank = rank.shiftLeft(3).add(BigInteger.valueOf(index));
        }
        return rank;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static int compare(TetreeKey a, TetreeKey b) {
        return a.compareTo(b);
    }
}
