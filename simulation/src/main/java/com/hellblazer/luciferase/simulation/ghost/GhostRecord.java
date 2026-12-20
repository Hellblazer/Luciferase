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

import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * One entity as a neighbour holds it for a tick: id, position, velocity and type (RDR-024 step 3b). It is valid
 * for the tick it was sent in and is discarded at the next snapshot; it has no age and nothing expires it.
 * Position and velocity are copied in and copied out.
 *
 * @param id       the entity id
 * @param position the entity's position at the tick's snapshot (finite)
 * @param velocity the entity's velocity at the tick's snapshot (finite)
 * @param type     the entity type; null when none is known
 * @author hal.hildebrand
 */
public record GhostRecord(String id, Point3f position, Vector3f velocity, EntityType type) {

    public GhostRecord {
        if (id == null) {
            throw new IllegalArgumentException("id cannot be null");
        }
        if (position == null || velocity == null) {
            throw new IllegalArgumentException("position and velocity cannot be null");
        }
        if (!Float.isFinite(position.x) || !Float.isFinite(position.y) || !Float.isFinite(position.z)
        || !Float.isFinite(velocity.x) || !Float.isFinite(velocity.y) || !Float.isFinite(velocity.z)) {
            throw new IllegalArgumentException("ghost " + id + " has a position or velocity that is not finite");
        }
        position = new Point3f(position);
        velocity = new Vector3f(velocity);
    }

    @Override
    public Point3f position() {
        return new Point3f(position);
    }

    @Override
    public Vector3f velocity() {
        return new Vector3f(velocity);
    }
}
