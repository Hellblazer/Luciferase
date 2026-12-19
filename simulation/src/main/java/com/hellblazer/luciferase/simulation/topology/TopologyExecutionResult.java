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

import java.util.List;
import java.util.UUID;

/**
 * Result of a topology change execution.
 *
 * @param success         true if execution succeeded
 * @param message         description of result or error
 * @param entitiesBefore  entity count before operation
 * @param entitiesAfter   entity count after operation
 * @param unrestoredEntities entities whose record a rollback could not move back to the bubble the accountant
 *                        restored them to (the destination refused it, or already held a copy of the id); empty
 *                        when the operation succeeded or every record went back. The message names them too.
 */
public record TopologyExecutionResult(
    boolean success,
    String message,
    int entitiesBefore,
    int entitiesAfter,
    List<UUID> unrestoredEntities
) {
    public TopologyExecutionResult {
        unrestoredEntities = List.copyOf(unrestoredEntities);
    }

    public TopologyExecutionResult(boolean success, String message, int entitiesBefore, int entitiesAfter) {
        this(success, message, entitiesBefore, entitiesAfter, List.of());
    }
}
