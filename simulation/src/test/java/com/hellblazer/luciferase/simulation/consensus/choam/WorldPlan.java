/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * What every node of a world of {@link OwnershipNodeMain}s has to be given alike: who the nodes are, where they are
 * reached, and the settings. It holds no secret; each node's keys are in a directory of its own.
 *
 * @param sites       the nodes. The first starts the group; the others join it
 * @param entities    how many entities, over all nodes
 * @param speed       the most an entity moves in a second, as a part of the world's edge
 * @param tick        the milliseconds between two ticks of a node
 * @param timeout     the milliseconds one submission may take before it is made again
 * @param viewGossip  the milliseconds between two gossip rounds of Fireflies
 * @param gossip      see {@link ChoamSettings}, as the next six; in milliseconds
 * @param broadcast   in milliseconds
 * @param batch       in milliseconds
 * @param slowestPace the milliseconds a node with nothing to order rests between two units; 0 for one that does not
 * @param flocks      how many flocks the entities move in, see {@link Flocks}; 0 if each goes by itself
 * @param flockRadius as a part of the world's edge
 * @param lease       the milliseconds a node runs its entities without the log having heard it, see {@link #recovery}; 0
 *                    if the nodes do not take over from one that dies
 * @param name        tells this world from another one by the same nodes
 * @author hal.hildebrand
 */
record WorldPlan(List<Site> sites, int entities, double speed, int tick, int timeout, int viewGossip, int gossip,
                 int broadcast, int batch, int epochLength, int epochs, int unitTimeout, int checkpointDelta,
                 int slowestPace, int flocks, double flockRadius, int lease, String name) {

    /**
     * @param endpoint  the host and port the others call
     * @param inception the first event of the node's identity, by which the others check its signatures
     */
    record Site(String endpoint, byte[] inception) {

        InceptionEvent event() {
            try {
                return (InceptionEvent) ProtobufEventFactory.from(KeyEvent_.parseFrom(inception));
            } catch (IOException e) {
                throw new IllegalArgumentException("Not a key event, for " + endpoint, e);
            }
        }

        SelfAddressingIdentifier identifier() {
            return (SelfAddressingIdentifier) event().getIdentifier();
        }

        Digest id() {
            return identifier().getDigest();
        }
    }

    private static final String       PLAN = "plan.json";
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** The settings of {@link OwnershipSimulation}, so that the two can be compared. */
    static WorldPlan of(List<Site> sites, int entities) {
        var choam = ChoamSettings.standard();
        return new WorldPlan(sites, entities, 0.1, 50, 5_000, (int) ChoamCluster.DEFAULT_VIEWS.toMillis(),
                             (int) choam.gossip().toMillis(), (int) choam.broadcast().toMillis(),
                             (int) choam.batch().toMillis(), choam.epochLength(), choam.numberOfEpochs(),
                             (int) choam.unitTimeout().toMillis(), choam.checkpointDelta(),
                             (int) choam.slowestPace().toMillis(), 0, 0.05, 0, UUID.randomUUID().toString());
    }

    WorldPlan withSites(List<Site> sites) {
        return new WorldPlan(sites, entities, speed, tick, timeout, viewGossip, gossip, broadcast, batch, epochLength,
                             epochs, unitTimeout, checkpointDelta, slowestPace, flocks, flockRadius, lease, name);
    }

    WorldPlan withLease(int lease) {
        return new WorldPlan(sites, entities, speed, tick, timeout, viewGossip, gossip, broadcast, batch, epochLength,
                             epochs, unitTimeout, checkpointDelta, slowestPace, flocks, flockRadius, lease, name);
    }

    /** Makes the identities of the nodes at these endpoints, each in {@code node-<i>} of the directory. */
    static List<Site> identities(Path directory, List<String> endpoints) {
        var entropy = new SecureRandom();
        var sites = new ArrayList<Site>();
        for (int i = 0; i < endpoints.size(); i++) {
            try (var disk = DiskIdentity.create(keys(directory.resolve("node-" + i)), entropy)) {
                var event = disk.kerl().getKeyEvent(disk.member().getIdentifier().getCoordinates());
                sites.add(new Site(endpoints.get(i), event.toKeyEvent_().toByteArray()));
            }
        }
        return sites;
    }

    /** Where a node keeps its identity, in the node's directory. */
    static Path keys(Path nodeDirectory) {
        return nodeDirectory.resolve("identity");
    }

    void write(Path directory) throws IOException {
        JSON.writeValue(directory.resolve(PLAN).toFile(), this);
    }

    static WorldPlan read(Path directory) throws IOException {
        return JSON.readValue(directory.resolve(PLAN).toFile(), WorldPlan.class);
    }

    static boolean isIn(Path directory) {
        return Files.exists(directory.resolve(PLAN));
    }

    @JsonIgnore
    List<Digest> members() {
        return sites.stream().map(Site::id).toList();
    }

    @JsonIgnore
    ChoamSettings choam() {
        return new ChoamSettings(Duration.ofMillis(gossip), Duration.ofMillis(batch), epochLength, epochs,
                                 Duration.ofMillis(unitTimeout), checkpointDelta)
        .withBroadcast(Duration.ofMillis(broadcast))
        .withSlowestPace(Duration.ofMillis(slowestPace));
    }

    /** How the nodes take over from one another, or null: the times are to one another as in {@link LeaseTimes#DEFAULT}. */
    @JsonIgnore
    OwnershipNode.Recovery recovery() {
        return lease == 0 ? null : new OwnershipNode.Recovery(
        new LeaseTimes(Duration.ofMillis(lease / 10), Duration.ofMillis(lease), Duration.ofMillis(lease / 10 * 11L),
                       Duration.ofMillis(lease / 20)), BackupTimes.DEFAULT);
    }

    @JsonIgnore
    Digest nonce() {
        return DigestAlgorithm.DEFAULT.digest(name);
    }

    /** The first events of all identities, by which any node checks what another has signed. */
    @JsonIgnore
    KERL.AppendKERL kerl() {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        sites.forEach(site -> kerl.append(site.event()));
        return kerl;
    }
}
