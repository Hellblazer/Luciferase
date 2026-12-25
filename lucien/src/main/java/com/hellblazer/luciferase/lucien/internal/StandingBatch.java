/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.internal;

import java.util.List;

/**
 * Suppressed in what a batch insert throws when the batch is stored all the same: the tree of its index left its forest,
 * or was split, after the batch was stored, so it could not be taken out again. It carries the ids of what stands.
 * <p>
 * <b>Not API.</b> This class is internal to the library, and may change or go in any release.
 *
 * @author hal.hildebrand
 */
public final class StandingBatch extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<?> ids;

    public StandingBatch(List<?> ids) {
        super("The batch stands: " + ids.size() + " entities are stored in a tree that takes no more writes", null, false,
              false);
        this.ids = List.copyOf(ids);
    }

    /** The batch that stands in {@code thrown}, or null. */
    public static StandingBatch of(Throwable thrown) {
        for (var suppressed : thrown.getSuppressed()) {
            if (suppressed instanceof StandingBatch standing) {
                return standing;
            }
        }
        return null;
    }

    public List<?> ids() {
        return ids;
    }
}
