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

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Objects;

/**
 * What a non-empty bubble tells its candidate neighbours at the advertise phase of a tick (RDR-024 step 3b,
 * Luciferase-rfxk9.7): where it is, how far its entities sense, and the tick. A neighbour that receives it
 * answers with a {@link GhostBatch} of the entities that pass {@link GhostRule} against these values.
 * <p>
 * The RDR names four fields: the sender's leaf key, its entity box, R and the tick. {@code leafSlack} is a fifth.
 * {@link GhostRule}'s never-miss argument needs every entity the sender owns to lie inside the sender's leaf, and
 * {@code BubbleSplitter} can give an entity to a child whose tetrahedron does not contain it. The sender knows
 * how far its entities lie outside its leaf; the receiver of the advert does not, so the sender says it here and
 * the leaf test is widened by it (see {@link GhostRule#shouldSend(float, float, float,
 * com.hellblazer.luciferase.lucien.tetree.Tet, EntityBox, float, double, double)}). It is zero for a bubble
 * whose entities are all inside its leaf, which is every bubble of the demo unless a split has assigned an
 * entity to its nearest child.
 * <p>
 * <b>The slack has a bound.</b> It widens the receiver's leaf test, not the set of candidate neighbours, which is the
 * leaves that touch the sender's. For two leaves A and B that is sound only while
 * {@code R + slackA + slackB} is below the clearance of the smaller of the two (the cube edge over the square root of 3):
 * past it, an entity of A that sits outside its leaf can sense one in a leaf that does not touch, and no ghost goes there.
 * The demo checks that bound for each pair of a bubble's leaf A and a candidate leaf B, with
 * {@code R_max} for R and the slack each advert carries (0 for a candidate that sent none, which is empty): a bubble with
 * entities is counted, once per tick, when some candidate's pair is at or past the bound
 * ({@code PredatorPreyGridSimulation#slackBeyondClearance()}), and it is logged; the demo does not stop. Only candidates are
 * examined, not leaves that do not touch A's, and R_max stands for R, so the count is an approximation and not a count of
 * missed ghosts: it can read 0 while two leaves that do not touch, each with a large slack, break the bound.
 *
 * @param leafKey   the sender's leaf key; the leaf is the tetrahedron the key names
 * @param entityBox the tight box around the sender's entities at the tick's snapshot; never empty (an empty
 *                  bubble sends no advert)
 * @param radius    R, the largest sensing radius over the sender's entities; zero or more
 * @param leafSlack the largest distance from any entity the sender owns to its leaf; zero or more
 * @param tick      the tick the advert is for
 * @author hal.hildebrand
 */
public record Advert(TetreeKey<?> leafKey, EntityBox entityBox, float radius, double leafSlack, long tick) {

    public Advert {
        Objects.requireNonNull(leafKey, "leafKey");
        Objects.requireNonNull(entityBox, "entityBox");
        if (entityBox.empty()) {
            throw new IllegalArgumentException("an empty bubble sends no advert");
        }
        if (!(radius >= 0f)) {
            throw new IllegalArgumentException("radius must be zero or positive, got " + radius);
        }
        if (!(leafSlack >= 0.0)) {
            throw new IllegalArgumentException("leafSlack must be zero or positive, got " + leafSlack);
        }
    }
}
