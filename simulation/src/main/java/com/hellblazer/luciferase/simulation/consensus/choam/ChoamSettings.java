/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import java.time.Duration;

/**
 * The CHOAM settings that a deployment may want to vary. All members of a group take the same.
 *
 * @param gossip          the time between two gossip rounds of the block producer, which bring what was not received
 * @param broadcast       the time between two rounds in which CHOAM passes on blocks and asks for those it misses
 * @param batch           how long a committee member waits for transactions to put into its next contribution
 * @param epochLength     Ethereal's levels per epoch
 * @param numberOfEpochs  Ethereal's epochs per view
 * @param unitTimeout     Ethereal's unit timeout
 * @param checkpointDelta how many views there are between checkpoints
 * @param epochsHeld      how many epochs a member holds before it drops the oldest
 * @param slowestPace     how long a member with nothing to order rests between two units; zero for one that does not
 *
 * @author hal.hildebrand
 */
public record ChoamSettings(Duration gossip, Duration broadcast, Duration batch, int epochLength, int numberOfEpochs,
                     Duration unitTimeout, int checkpointDelta, int epochsHeld, Duration slowestPace) {

    /**
     * What Delos's CHOAM holds by default from 0.5.5. A member is given its Ethereal settings here, so it has to be set:
     * Ethereal's own default is 5.
     */
    static final int EPOCHS_HELD = 50;

    /** The time between two gossip rounds of Fireflies of a group whose {@link GroupPlan} has no other. */
    public static final Duration DEFAULT_VIEWS = Duration.ofMillis(10);

    /** With {@code gossip} for both kinds of rounds. */
    public ChoamSettings(Duration gossip, Duration batch, int epochLength, int numberOfEpochs, Duration unitTimeout,
                  int checkpointDelta) {
        this(gossip, gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, EPOCHS_HELD,
             Duration.ZERO);
    }

    /** The epoch shape of Delos's TestCHOAM, gossiping every 5 ms, with no checkpoint in the life of a test. */
    public static ChoamSettings standard() {
        return new ChoamSettings(Duration.ofMillis(5), Duration.ofMillis(15), 33, 12, Duration.ofSeconds(5), 1_000);
    }

    /** Both kinds of rounds at this interval. */
    public ChoamSettings withGossip(Duration gossip) {
        return new ChoamSettings(gossip, gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withBroadcast(Duration broadcast) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withBatch(Duration batch) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withEpochs(int epochLength, int numberOfEpochs) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withUnitTimeout(Duration unitTimeout) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withCheckpointDelta(int checkpointDelta) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withEpochsHeld(int epochsHeld) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    public ChoamSettings withSlowestPace(Duration slowestPace) {
        return new ChoamSettings(gossip, broadcast, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta,
                                 epochsHeld, slowestPace);
    }

    @Override
    public String toString() {
        return "gossip=%dms broadcast=%dms batch=%dms epochLength=%d epochs=%d unitTimeout=%dms checkpointDelta=%d epochsHeld=%d slowestPace=%dms"
        .formatted(
        gossip.toMillis(), broadcast.toMillis(), batch.toMillis(), epochLength, numberOfEpochs, unitTimeout.toMillis(),
        checkpointDelta, epochsHeld, slowestPace.toMillis());
    }
}
