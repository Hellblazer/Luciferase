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
 * <p>
 * A region that does not start can hold others at their start, which wait for its report. Only a backup that lacks its
 * region does so for good. A report that cannot be sent, because one item of it is too big for a message, is a fault in
 * the code too, and is logged and no more: one entity, with all that is said of it, fits in any message
 * ({@code EntityIdentifiers}), and a takeover of either region makes such a report anew.
 */
public sealed interface RecoveryFault {

    UUID region();

    /**
     * The confirmed backup that the region waits for lacks it. It is for good: a copy of the backup exists, so that no stop
     * is asked for, and every new host of the region is given the same backup.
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
