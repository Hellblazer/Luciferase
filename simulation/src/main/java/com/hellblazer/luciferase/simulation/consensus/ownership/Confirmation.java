/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * A backup that the log accepted as confirmed, and who keeps it. In a world whose log names no keepers they are
 * {@link Keepers#NONE}.
 */
public record Confirmation(BackupName name, Keepers keepers) {
    public Confirmation {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(keepers, "keepers");
    }
}
