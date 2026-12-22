/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

/**
 * What a perception senses when its bubble holds ghosts (RDR-024 step 3b, Luciferase-rfxk9.7): the bubble's own
 * snapshot and a second snapshot over its ghosts, answered as one source.
 * <p>
 * <b>Why two snapshots.</b> {@link BubbleSnapshot} is immutable, and its grid is anchored at the lowest corner of
 * its records with the extent of its owned records as the clamp. A ghost lies outside that extent and would be
 * given cube numbers that wrap in the 21-bit key, so a ghost cannot be added to the owned snapshot. The ghosts are
 * a snapshot of their own, built with {@link BubbleSnapshot#ofOwned} (no owner id, so
 * {@code EnhancedBubble.recordSnapshot} refuses it and it can never replace the bubble's entity box).
 * <p>
 * <b>Merge before truncation.</b> This source answers a range query with the union of both snapshots' answers.
 * {@link Perception#nearest} takes its {@code k} nearest from that union, so a ghost nearer than an owned entity
 * displaces it. An id is returned once: when the bubble owns an id and also holds a ghost of it (a state the purge on taking
 * ownership and the receiver's refusal of a ghost of an owned id prevent; this is the last defence), the owned record is the one returned, whatever the ghost's position; when two
 * senders sent a ghost of one id (a state a bug can cause), one is returned.
 * <p>
 * <b>Order.</b> A result is in id order, as {@link Perception} needs it, and no query compares ids. Each snapshot ranks
 * its own records by id ({@link BubbleSnapshot#atRank}), but a rank in one snapshot says nothing about a rank in the
 * other, so a result that mixes owned and ghost records cannot be ordered by either. When this source is built it
 * merges the two id-ordered runs once and numbers the union: each owned record and each returned ghost gets its place
 * in the union's id order (an id held by both is numbered once, at the owned record; ghosts of one id share a number).
 * A query takes each snapshot's answer as a run of ranks, ascending, and merges the two runs by comparing the union
 * numbers, which are ints. The only id compares in this class are the O(owned + ghosts) of that one merge per tick and bubble; each snapshot sorts its own ids once when it is built.
 * <p>
 * A zero-radius perception is not given this source: it reads the owned snapshot only.
 *
 * @author hal.hildebrand
 */
public final class GhostMergedSource implements Perception.Source {

    private final BubbleSnapshot owned;
    private final BubbleSnapshot ghosts;
    /**
     * The rank of each owned record in the union's id order, indexed by its rank in {@code owned}; an increasing
     * sequence, since both orders are by id. Null when there are no ghosts, when the union order is the owned order.
     */
    private final int[] ownedUnionRank;
    /**
     * The rank of each ghost record in the union's id order, indexed by its rank in {@code ghosts}; -1 for a ghost
     * the union does not return (one whose id the bubble owns). Ghosts of one id share a number, so that a query
     * returns one of them.
     */
    private final int[] ghostUnionRank;

    /**
     * @param owned  the bubble's own snapshot
     * @param ghosts a snapshot of its ghosts, with no owner id
     */
    public GhostMergedSource(BubbleSnapshot owned, BubbleSnapshot ghosts) {
        if (owned == null || ghosts == null) {
            throw new IllegalArgumentException("both snapshots are needed");
        }
        this.owned = owned;
        this.ghosts = ghosts;
        if (ghosts.size() == 0) {
            ownedUnionRank = null;
            ghostUnionRank = null;
            return;
        }
        // Merge the two id-ordered runs once, here, and number the union. This is the only place ids are compared:
        // a query then merges two runs of ints. An id both hold is numbered once, at the owned record.
        int n = owned.size();
        int m = ghosts.size();
        ownedUnionRank = new int[n];
        ghostUnionRank = new int[m];
        int i = 0, j = 0, next = 0;
        String lastGhostId = null;
        while (i < n || j < m) {
            if (j == m) {
                ownedUnionRank[i++] = next++;
                continue;
            }
            var ghostId = ghosts.atRank(j).id();
            // The owned record goes first when it is not after the ghost: on equal ids it wins, and the ghost is
            // dropped when the loop reaches it, below.
            if (i < n && owned.atRank(i).id().compareTo(ghostId) <= 0) {
                ownedUnionRank[i++] = next++;
                continue;
            }
            // A ghost of an id the bubble owns sorts after its owned record, so that record is the one just
            // numbered. A ghost whose id repeats the ghost before it takes that ghost's number.
            if (i > 0 && owned.atRank(i - 1).id().equals(ghostId)) {
                ghostUnionRank[j++] = -1;
            } else if (ghostId.equals(lastGhostId)) {
                ghostUnionRank[j] = ghostUnionRank[j - 1];
                j++;
            } else {
                ghostUnionRank[j++] = next++;
            }
            lastGhostId = ghostId;
        }
    }

    /** The union's records within {@code radius} of {@code center}, in id order. */
    @Override
    public List<EntityRecord> within(Point3f center, float radius) {
        if (ownedUnionRank == null) {
            return owned.within(center, radius);
        }
        var a = owned.withinRanks(center, radius);
        var g = ghosts.withinRanks(center, radius);
        var found = new ArrayList<EntityRecord>(a.length + g.length);
        int i = 0, j = 0;
        int lastGhost = -1;
        // Merge two ascending runs of union ranks, skipping the ghosts the union does not return and every ghost
        // after the first of an id.
        while (true) {
            while (j < g.length && (ghostUnionRank[g[j]] < 0 || ghostUnionRank[g[j]] == lastGhost)) {
                j++;
            }
            if (j == g.length) {
                while (i < a.length) {
                    found.add(owned.atRank(a[i++]));
                }
                return found;
            }
            if (i == a.length || ghostUnionRank[g[j]] < ownedUnionRank[a[i]]) {
                lastGhost = ghostUnionRank[g[j]];
                found.add(ghosts.atRank(g[j++]));
            } else {
                found.add(owned.atRank(a[i++]));
            }
        }
    }

    /** Both snapshots test the radius as a perception does, and the merge only drops records. */
    @Override
    public boolean filtersByRadius() {
        return true;
    }

    /** The union's order is id order, so {@link #within} needs no sort. */
    @Override
    public List<EntityRecord> withinInIdOrder(Point3f center, float radius) {
        return within(center, radius);
    }
}
