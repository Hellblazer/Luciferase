/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.time.Duration;

/**
 * The times of the backups (RDR-025, "Backups"). No safety depends on them.
 *
 * @param interval how often a node sends its backup
 * @param repeat   how often a member that has not answered is asked again
 * @param answers  how long a node waits for the answers of all members before it goes on with the newest backup so far
 * @param known    how long it waits if no answer has a backup and the map says that there was one
 * @param alone    a node that for so long neither had a backup confirmed nor a batch applied stops running its entities:
 *                 what it computes on would be lost in a takeover
 */
public record BackupTimes(Duration interval, Duration repeat, Duration answers, Duration known, Duration alone) {

    public static final BackupTimes DEFAULT = new BackupTimes(Duration.ofSeconds(1), Duration.ofMillis(250),
                                                              Duration.ofSeconds(1), Duration.ofSeconds(5),
                                                              Duration.ofSeconds(5));

    public BackupTimes {
        if (!interval.isPositive() || !repeat.isPositive() || !answers.isPositive() || known.compareTo(answers) < 0
            || alone.compareTo(interval) <= 0) {
            throw new IllegalArgumentException(
            "interval " + interval + ", repeat " + repeat + ", answers " + answers + ", known " + known + ", alone "
            + alone);
        }
    }
}
