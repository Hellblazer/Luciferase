/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * What a member has of what it was asked for. It answers only once its maps say that the run is closed: from then on it
 * takes no backup of that run, so the answer stays right.
 *
 * @param backup    the backup, or null if it has none
 * @param keeperRun in a direct world, the run of the member that answers. Else 0
 */
public record BackupAnswer(BackupAsk ask, Backup backup, long keeperRun) implements NodeMessage {

    public BackupAnswer {
        Objects.requireNonNull(ask, "ask");
        if (backup != null && !(backup.node().equals(ask.node()) && backup.run() == ask.run()
                                && (ask.name() == null || ask.name().equals(backup.name())))) {
            throw new IllegalArgumentException("another backup than the one asked for: " + ask);
        }
    }

    /** Of a world whose log names no keepers. */
    public BackupAnswer(BackupAsk ask, Backup backup) {
        this(ask, backup, 0);
    }
}
