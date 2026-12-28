/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * One member of a group as the log's users see it: its view and its CHOAM. A node of a {@link ChoamCluster}, or a
 * {@link NetworkNode}, which has its process to itself. What the two have to make in the same way is made here.
 *
 * @author hal.hildebrand
 */
interface GroupMember {

    /**
     * How many epochs of the ordering a member holds. This is the default of CHOAM's producer, which one that is given an
     * Ethereal configuration of its own does not have: that holds 5, and members far behind then lose epochs.
     */
    int EPOCHS_HELD = 50;

    View view();

    CHOAM choam();

    /** The members of CHOAM's own context: those whose submissions this one accepts. */
    default Set<Digest> choamMembers() {
        return ChoamCluster.members(choam().context());
    }

    /** How many seats a committee has: one for each ring of a context. */
    static int seats(int bias, int cardinality) {
        return context(DigestAlgorithm.DEFAULT.getOrigin(), bias, cardinality).getRingCount();
    }

    /** As many founders as a committee has seats: the first in the order of their ids. */
    static List<Digest> founders(Collection<Digest> members, int bias) {
        return members.stream().sorted().limit(seats(bias, members.size())).toList();
    }

    /** The founding by these members, which every member of the group has to be given alike. */
    static Founding founding(List<Digest> founders, ChoamSettings settings, Digest nonce) {
        return new Founding(founders, Founding.settings(DigestAlgorithm.DEFAULT, settings.checkpointDelta(), List.of()),
                            nonce);
    }

    /** The context a member's CHOAM starts with: that of its view, by the id, and with nobody in it. */
    static DynamicContext<Member> context(Digest id, int bias, int cardinality) {
        return DynamicContext.<Member>newBuilder()
                             .setId(id)
                             .setBias(bias)
                             .setpByz(ChoamCluster.P_BYZ)
                             .setCardinality(cardinality)
                             .build();
    }

    /** The parameters of a member's CHOAM, but for where it keeps its blocks. */
    static Parameters.Builder parameters(Founding founding, ChoamSettings settings) {
        return Parameters.newBuilder()
                         .setFounding(founding)
                         .setGossipDuration(settings.gossip())
                         .setBootstrap(BootstrapParameters.newBuilder()
                                                          .setGossipDuration(Duration.ofMillis(10))
                                                          .setMaxSyncBlocks(1_000)
                                                          .setMaxViewBlocks(1_000)
                                                          .build())
                         .setProducer(ProducerParameters.newBuilder()
                                                        .setMaxBatchCount(15_000)
                                                        .setMaxBatchByteSize(8 * 1024 * 1024)
                                                        .setGossipDuration(settings.gossip())
                                                        .setBatchInterval(settings.batch())
                                                        .setEthereal(Config.newBuilder()
                                                                           .setEpochLength(settings.epochLength())
                                                                           .setNumberOfEpochs(settings.numberOfEpochs())
                                                                           .setEpochsHeld(EPOCHS_HELD)
                                                                           .setUnitTimeoutMillis(
                                                                           settings.unitTimeout().toMillis())
                                                                           .setSlowestPace(settings.slowestPace()))
                                                        .build())
                         .setCheckpointBlockDelta(settings.checkpointDelta());
    }

    /** What a member's CHOAM applies the log to, before the member and its routers are filled in. */
    static RuntimeParameters.Builder runtime(ClusterExecutor executor) {
        return RuntimeParameters.newBuilder()
                                .setProcessor(executor)
                                .setRestorer(executor.restorer())
                                .setCheckpointer(executor.checkpointer());
    }
}
