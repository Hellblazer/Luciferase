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
import com.hellblazer.delos.context.Context;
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
import java.util.stream.Collectors;

/**
 * One member of a group as the log's users see it: its view and its CHOAM. A {@link NetworkNode}, or
 * a node of a group that shares one process, in tests. What the two have to make in the same way is made here.
 *
 * @author hal.hildebrand
 */
public interface GroupMember {

    /** Of the contexts of all members alike: four rings, and so a committee of four with a majority of three. */
    int    BIAS  = 3;
    double P_BYZ = 0.1;


    View view();

    CHOAM choam();

    /** The members of CHOAM's own context: those whose submissions this one accepts. */
    default Set<Digest> choamMembers() {
        return members(choam().context());
    }

    /** The member identifiers of a context. */
    static Set<Digest> members(Context<?> context) {
        return context.allMembers().map(m -> ((Member) m).getId()).collect(Collectors.toSet());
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
                             .setpByz(P_BYZ)
                             .setCardinality(cardinality)
                             .build();
    }

    /** The parameters of a member's CHOAM, but for where it keeps its blocks. */
    static Parameters.Builder parameters(Founding founding, ChoamSettings settings) {
        return Parameters.newBuilder()
                         .setFounding(founding)
                         .setGossipDuration(settings.broadcast())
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
                                                                           .setUnitTimeoutMillis(
                                                                           settings.unitTimeout().toMillis())
                                                                           .setEpochsHeld(settings.epochsHeld())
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
