/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityManager#mayHaveBoundedEntities()} is false only while every entity the manager has held is a point
 * (Luciferase-8znoq.71). Every way to give an entity bounds must therefore go through the manager, which sets the flag.
 *
 * @author hal.hildebrand
 */
class EntityManagerBoundsFlagTest {

    private final EntityManager<MortonKey, LongEntityID, String> manager = new EntityManager<>(
    new SequentialLongIDGenerator());

    private LongEntityID point(long n) {
        var id = new LongEntityID(n);
        manager.createOrUpdateEntity(id, "e" + n, new Point3f(n, n, n), null);
        return id;
    }

    @Test
    void pointsDoNotSetTheFlag() {
        point(1);
        point(2);
        assertFalse(manager.mayHaveBoundedEntities());
    }

    @Test
    void everyPathThatGivesBoundsSetsIt() {
        var bounds = new EntityBounds(new Point3f(0, 0, 0), new Point3f(1, 1, 1));
        manager.createOrUpdateEntity(new LongEntityID(1), "a", new Point3f(0, 0, 0), bounds);
        assertTrue(manager.mayHaveBoundedEntities(), "a box on creation");

        var viaBounds = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var id = new LongEntityID(2);
        viaBounds.createOrUpdateEntity(id, "b", new Point3f(0, 0, 0), null);
        assertFalse(viaBounds.mayHaveBoundedEntities());
        viaBounds.setEntityBounds(id, bounds);
        assertTrue(viaBounds.mayHaveBoundedEntities(), "setEntityBounds");

        var viaShape = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        viaShape.createOrUpdateEntity(id, "c", new Point3f(0, 0, 0), null);
        viaShape.setEntityCollisionShape(id, new SphereShape(new Point3f(0, 0, 0), 1f));
        assertTrue(viaShape.mayHaveBoundedEntities(), "setEntityCollisionShape");
    }

    /**
     * The undo of a failed batch writes the bounds back without {@code setEntityBounds}: the bounds listeners, which
     * forget what an index's nodes hold of the old bounds, hear of it all the same.
     */
    @Test
    void theBoundsListenersHearOfBoundsPutBack() {
        var id = new LongEntityID(1);
        var before = new EntityBounds(new Point3f(0, 0, 0), new Point3f(1, 1, 1));
        manager.createOrUpdateEntity(id, "a", new Point3f(0, 0, 0), before);
        var records = manager.recordsOf(id);
        manager.setEntityBounds(id, new EntityBounds(new Point3f(0, 0, 0), new Point3f(5, 5, 5)));
        var told = new ArrayList<LongEntityID>();
        manager.addBoundsListener(told::add);

        manager.restoreEntity(id, records);

        assertEquals(before.getMax(), manager.getEntityBounds(id).getMax(), "put back");
        assertEquals(List.of(id), told);
    }

    /**
     * An entity handed out by {@code getEntity} cannot be given bounds behind the manager's back: the setters are
     * not public. (Before, {@code getEntity(id).setBounds(...)} left the flag false and the standard cull skipped the
     * test of the boxes of nodes the frustum rejects.)
     */
    @Test
    void anEntityCannotBeGivenBoundsOutsideTheManager() {
        var setters = Arrays.stream(Entity.class.getMethods())
                            .filter(m -> m.getName().equals("setBounds") || m.getName().equals("setCollisionShape"))
                            .filter(m -> Modifier.isPublic(m.getModifiers()))
                            .map(m -> m.getName())
                            .toList();
        assertEquals(0, setters.size(), "public setters on Entity: " + setters);
    }
}
