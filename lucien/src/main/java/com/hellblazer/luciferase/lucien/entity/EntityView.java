/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.entity;

import javax.vecmath.Point3f;
import java.util.Objects;

/**
 * What an index held of one entity at one moment: its content, its position and its bounds, read together. It does not
 * follow the entity.
 *
 * @param content  what the entity carries; null for an entity that carries none
 * @param position where the entity is, a copy
 * @param bounds   the entity's bounds; null for an entity without any
 * @author hal.hildebrand
 */
public record EntityView<Content>(Content content, Point3f position, EntityBounds bounds) {

    public EntityView {
        position = new Point3f(Objects.requireNonNull(position, "position"));
    }
}
