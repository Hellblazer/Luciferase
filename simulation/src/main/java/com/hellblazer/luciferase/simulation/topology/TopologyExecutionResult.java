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
 * @param unrestoredEntities each entity once whose record a rollback could not move back to the bubble the
 *                        accountant restored it to: the destination refused it, already held a copy of the id, or
 *                        the move failed. Where the destination refused the record, the record stays in the bubble it came from, which may
 *                        be a bubble the grid no longer holds (a discarded split child or collapse parent), and the
 *                        accountant entry moves there so the accountant names the bubble that holds the record
 *                        (Luciferase-fy4fu). Where the destination already held the id, its copy stays and the other
 *                        is dropped (logged at error with both records). Where neither bubble would take the
 *                        record it is lost, and the accountant keeps naming the bubble it restored the entity to.
 *                        An entity the rollback found with no record to move, or with no bubble object to move
 *                        it between, is counted in the log only and is not listed here. Empty when the
 *                        operation succeeded or every record went back. The message names the listed entities too.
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
