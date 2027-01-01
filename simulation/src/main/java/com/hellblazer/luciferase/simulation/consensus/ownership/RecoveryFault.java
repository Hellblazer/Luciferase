/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.UUID;

/**
 * A fault in the code that a takeover of a direct world ran into: the rules exclude both kinds. It names the region and
 * what is wrong with it, is logged and reported, and changes nothing: the region does not run, no stop is asked for it
 * and there is no operator's path yet (the project owner's decision of 2027-01-01, "report only for the stuck region").
 * An operator's command for such a region comes with increment 7.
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
     * A report names an entity as missing, and the region's backup does not owe that handover either.
     *
     * @param epoch    the region's epoch
     * @param reporter the region that reported
     * @param crossing the handover that the reporter got from the region, has no more and has no confirmed backup of,
     *                 and that the region's backup does not owe
     */
    record Contradiction(UUID region, long epoch, UUID reporter, Crossing crossing) implements RecoveryFault {
    }
}
