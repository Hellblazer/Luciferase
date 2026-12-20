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

/**
 * The messages bubbles send each other at a tick's advertise and send phases (RDR-024 step 3b,
 * Luciferase-rfxk9.7). Messages are addressed to a bubble by the key of the leaf it owns and are delivered to that
 * bubble only. The earlier {@code GhostChannel} family is not used and not changed; exchange between hosts is
 * future work.
 * <p>
 * The tick's phases are barriered, so a receiver reads its mailbox after every sender has finished sending that
 * kind of message. The order a mailbox returns its messages in is not part of the contract: a receiver's result
 * must not depend on it.
 *
 * @author hal.hildebrand
 */
public interface BubbleExchange {

    /** Delivers {@code advert} to the bubble that owns the leaf {@code to}. */
    void send(TetreeKey<?> to, Advert advert);

    /** Delivers {@code batch} to the bubble that owns the leaf {@code to}. */
    void send(TetreeKey<?> to, GhostBatch batch);

    /** The adverts delivered to the bubble that owns the leaf {@code to} since the last {@link #clear()}; a copy. */
    List<Advert> adverts(TetreeKey<?> to);

    /** The batches delivered to the bubble that owns the leaf {@code to} since the last {@link #clear()}; a copy. */
    List<GhostBatch> batches(TetreeKey<?> to);

    /** Drops every undelivered or unread message: a tick starts with empty mailboxes. */
    void clear();
}
