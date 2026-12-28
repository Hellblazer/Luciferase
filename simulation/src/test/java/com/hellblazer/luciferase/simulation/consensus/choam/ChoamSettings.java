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
 * The CHOAM settings that phase 1 of RDR-025 varies. All members of a group take the same.
 *
 * @param gossip          the time between two gossip rounds, of CHOAM and of its block producer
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
record ChoamSettings(Duration gossip, Duration batch, int epochLength, int numberOfEpochs, Duration unitTimeout,
                     int checkpointDelta, int epochsHeld, Duration slowestPace) {

    /**
     * What Delos's CHOAM holds by default from 0.5.5. A member is given its Ethereal settings here, so it has to be set:
     * Ethereal's own default is 5.
     */
    static final int EPOCHS_HELD = 50;

    ChoamSettings(Duration gossip, Duration batch, int epochLength, int numberOfEpochs, Duration unitTimeout,
                  int checkpointDelta) {
        this(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, EPOCHS_HELD, Duration.ZERO);
    }

    /** Delos's TestCHOAM epoch shape, gossiping every 5 ms, with no checkpoint in the life of a test. */
    static ChoamSettings standard() {
        return new ChoamSettings(Duration.ofMillis(5), Duration.ofMillis(15), 33, 12, Duration.ofSeconds(5), 1_000);
    }

    ChoamSettings withGossip(Duration gossip) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withBatch(Duration batch) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withEpochs(int epochLength, int numberOfEpochs) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withUnitTimeout(Duration unitTimeout) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withCheckpointDelta(int checkpointDelta) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withEpochsHeld(int epochsHeld) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    ChoamSettings withSlowestPace(Duration slowestPace) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, epochsHeld,
                                 slowestPace);
    }

    @Override
    public String toString() {
        return "gossip=%dms batch=%dms epochLength=%d epochs=%d unitTimeout=%dms checkpointDelta=%d epochsHeld=%d slowestPace=%dms"
        .formatted(
        gossip.toMillis(), batch.toMillis(), epochLength, numberOfEpochs, unitTimeout.toMillis(), checkpointDelta,
        epochsHeld, slowestPace.toMillis());
    }
}
