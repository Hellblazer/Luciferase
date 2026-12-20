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
 *                        move failed; and an entity held by a bubble the operation added (a split child, a collapse
 *                        parent) that still holds records, which stays in the grid. Where the destination refused the
 *                        record, it stays in the bubble it came from and the accountant entry moves there
 *                        (Luciferase-fy4fu); that bubble stays in the grid (the undo skips a bubble that holds records),
 *                        next to the restored one, until the owner decides what it becomes. Where the destination already held the id, its copy stays
 *                        and the other is dropped (logged at error with both records). Where neither bubble would take
 *                        the record it is lost (logged at error with the whole record), and the accountant keeps naming
 *                        the bubble it restored the entity to. An entity the rollback found with no record to move, or
 *                        with no bubble object to move it between, is counted in the log only and is not listed here.
 *                        Empty when the operation succeeded or every record went back. The message names the listed
 *                        entities too.
 */
public record TopologyExecutionResult(
    boolean success,
    String message,
    int entitiesBefore,
    int entitiesAfter,
    List<UUID> unrestoredEntities
) {
    public TopologyExecutionResult {
        unrestoredEntities = List.copyOf(new LinkedHashSet<>(unrestoredEntities));
    }

    public TopologyExecutionResult(boolean success, String message, int entitiesBefore, int entitiesAfter) {
        this(success, message, entitiesBefore, entitiesAfter, List.of());
    }
}
