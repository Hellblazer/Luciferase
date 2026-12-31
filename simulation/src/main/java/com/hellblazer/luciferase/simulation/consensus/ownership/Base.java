/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * What a region of a direct world can be started from ({@link OwnershipMaps#base}).
 *
 * @param backup  the confirmed backup
 * @param epoch   the epoch at which the backup's run had the region: it finds the region in the backup
 * @param keepers who keeps the backup
 */
public record Base(BaseName backup, long epoch, Keepers keepers) {
    public Base {
        Objects.requireNonNull(backup, "backup");
        Objects.requireNonNull(keepers, "keepers");
    }
}
