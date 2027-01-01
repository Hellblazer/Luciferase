/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.UUID;

/**
 * Why a region of a direct world that was taken over is left waiting although nothing more will come. It is logged and
 * reported, the region does not run, and nothing is changed by it: no stop is asked for it and there is no operator's
 * path yet (the project owner's decision of 2027-01-01, "report only for the stuck region"). An operator's command for
 * such a region comes with increment 7.
 */
public sealed interface RecoveryFault {

    UUID region();

    /**
     * The confirmed backup that the region waits for lacks it.
     *
     * @param epoch  the region's epoch
     * @param backup the backup
     */
    record LacksRegion(UUID region, long epoch, BaseName backup) implements RecoveryFault {
    }

    /**
     * What a report says of the region cannot be reconciled with its backup.
     *
     * @param epoch    the region's epoch
     * @param reporter the region that reported
     * @param crossing what the reporter got from the region, has no more and has no confirmed backup of, and that the
     *                 region's backup does not owe
     */
    record Contradiction(UUID region, long epoch, UUID reporter, Crossing crossing) implements RecoveryFault {
    }
}
