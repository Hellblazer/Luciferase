/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.topology;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * Result of a topology change execution.
 *
 * @param success         true if execution succeeded
 * @param message         description of result or error
 * @param entitiesBefore  entity count before operation
 * @param entitiesAfter   entity count after operation
 * @param unrestoredEntities each entity once that a failed operation's undo did not put back in full. It lists:
 *                        an entity whose record the rollback could not move back to the bubble the accountant
 *                        restored it to, because the destination refused it, already held a copy of the id, or the
 *                        move failed; an entity whose record no bubble would take (lost); and an entity held by a
 *                        bubble the operation added (a split child, a collapse parent) that still held records when the
 *                        undo finished (lost). Where the destination already held the id, its copy stays and the other is
 *                        dropped (logged at error with both records). An entity the rollback found with no record to
 *                        move, with no bubble object to move it between, or with no accountant entry is listed too: the
 *                        accountant total and the bubble total can then differ (the only case in which they do).
 *                        Empty when the operation succeeded or every record went back. The message names the listed
 *                        entities too.
 * @param lostEntities    the subset of {@code unrestoredEntities} that were declared LOST (Luciferase-fy4fu): the
 *                        records a bubble added by the failed operation still held at the end of the undo, and the records the splitter's or merger's own undo declared lost (the
 *                        restored bubble refused them, or the splitter's own put-back threw), and the records that no
 *                        bubble would take. Each record is logged in full at error and its accountant entry is
 *                        removed. A bubble that held lost records is removed from the grid and the accountant, so the
 *                        grid ends as the restored bubbles with no child of them and no id points at an
 *                        unregistered bubble.
 */
public record TopologyExecutionResult(
    boolean success,
    String message,
    int entitiesBefore,
    int entitiesAfter,
    List<UUID> unrestoredEntities,
    List<UUID> lostEntities
) {
    public TopologyExecutionResult {
        unrestoredEntities = List.copyOf(new LinkedHashSet<>(unrestoredEntities));
        lostEntities = List.copyOf(new LinkedHashSet<>(lostEntities));
    }

    public TopologyExecutionResult(boolean success, String message, int entitiesBefore, int entitiesAfter) {
        this(success, message, entitiesBefore, entitiesAfter, List.of(), List.of());
    }

    public TopologyExecutionResult(boolean success, String message, int entitiesBefore, int entitiesAfter,
                                   List<UUID> unrestoredEntities) {
        this(success, message, entitiesBefore, entitiesAfter, unrestoredEntities, List.of());
    }
}
