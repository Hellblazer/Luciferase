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

import java.util.List;
import java.util.Objects;

/**
 * The entities one bubble sends one neighbour at the send phase of a tick (RDR-024 step 3b): the ones that pass
 * {@link GhostRule} against the neighbour's {@link Advert}. A batch replaces everything the receiver held from
 * that sender; it may be empty, and an empty batch is still sent.
 *
 * @param leafKey the sender's leaf key
 * @param tick    the tick the batch is for
 * @param ghosts  the entities, in id order as the sender listed them; an immutable copy
 * @author hal.hildebrand
 */
public record GhostBatch(TetreeKey<?> leafKey, long tick, List<GhostRecord> ghosts) {

    public GhostBatch {
        Objects.requireNonNull(leafKey, "leafKey");
        ghosts = List.copyOf(ghosts);
    }
}
