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
import java.util.HashSet;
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
 * A zero-radius perception is not given this source: it reads the owned snapshot only.
 *
 * @author hal.hildebrand
 */
public final class GhostMergedSource implements Perception.Source {

    private final BubbleSnapshot owned;
    private final BubbleSnapshot ghosts;
    private final HashSet<String> ownedIds;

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
        this.ownedIds = ghosts.size() == 0 ? new HashSet<>() : idsOf(owned);
    }

    private static HashSet<String> idsOf(BubbleSnapshot snapshot) {
        var ids = new HashSet<String>(Math.max(16, snapshot.size() * 2));
        for (var r : snapshot.records()) {
            ids.add(r.id());
        }
        return ids;
    }

    @Override
    public List<EntityRecord> within(Point3f center, float radius) {
        var found = new ArrayList<EntityRecord>(owned.within(center, radius));
        if (ghosts.size() > 0) {
            var seen = new HashSet<String>();
            for (var ghost : ghosts.within(center, radius)) {
                if (!ownedIds.contains(ghost.id()) && seen.add(ghost.id())) {
                    found.add(ghost);
                }
            }
        }
        return found;
    }
}
