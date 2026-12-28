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
 * The CHOAM settings that phase 1 of RDR-025 varies.
 *
 * @param gossip          the time between two gossip rounds, of CHOAM and of its block producer
 * @param batch           how long a committee member waits for transactions to put into its next contribution
 * @param epochLength     Ethereal's levels per epoch
 * @param numberOfEpochs  Ethereal's epochs per view
 * @param unitTimeout     Ethereal's unit timeout
 * @param checkpointDelta CHOAM's checkpoint block delta
 * @param slowestPace     how long an idle member rests between two units; zero for one that does not rest
 *
 * @author hal.hildebrand
 */
record ChoamSettings(Duration gossip, Duration batch, int epochLength, int numberOfEpochs, Duration unitTimeout,
                     int checkpointDelta, Duration slowestPace) {

    /** Delos's default. An idle epoch then takes some 16 s. */
    static final Duration RESTING = Duration.ofSeconds(1);

    /**
     * Delos's TestCHOAM epoch shape, gossiping every 5 ms, with no checkpoint in the life of a test. Members do not rest,
     * so epochs and views also pass while there is nothing to order.
     */
    static ChoamSettings standard() {
        return new ChoamSettings(Duration.ofMillis(5), Duration.ofMillis(15), 33, 12, Duration.ofSeconds(5), 1_000,
                                 Duration.ZERO);
    }

    ChoamSettings withGossip(Duration gossip) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    ChoamSettings withBatch(Duration batch) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    ChoamSettings withEpochs(int epochLength, int numberOfEpochs) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    ChoamSettings withUnitTimeout(Duration unitTimeout) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    ChoamSettings withCheckpointDelta(int checkpointDelta) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    ChoamSettings withSlowestPace(Duration slowestPace) {
        return new ChoamSettings(gossip, batch, epochLength, numberOfEpochs, unitTimeout, checkpointDelta, slowestPace);
    }

    @Override
    public String toString() {
        return "gossip=%dms batch=%dms epochLength=%d epochs=%d unitTimeout=%dms checkpointDelta=%d slowestPace=%dms".formatted(
        gossip.toMillis(), batch.toMillis(), epochLength, numberOfEpochs, unitTimeout.toMillis(), checkpointDelta,
        slowestPace.toMillis());
    }
}
