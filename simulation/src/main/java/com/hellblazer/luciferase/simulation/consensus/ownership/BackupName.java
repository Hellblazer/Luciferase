/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * Names one backup of a run (RDR-025, "Backups"). The node and the run are known where it stands.
 *
 * @param tick   the node's tick at which it was taken; a later backup of a run has a higher one
 * @param height the height of the maps in it: every entry up to there is in the backup
 */
public record BackupName(long tick, long height) {

    public BackupName {
        if (tick < 1 || height < 0) {
            throw new IllegalArgumentException("no backup has tick " + tick + " and height " + height);
        }
    }
}
