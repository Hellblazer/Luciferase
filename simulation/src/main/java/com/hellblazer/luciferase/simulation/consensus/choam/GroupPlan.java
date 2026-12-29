/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * What every {@link NetworkNode} of a group has to be given alike: who the members are, where they are reached, and the
 * settings. It holds no secret.
 *
 * @param sites      the members. The first starts the group; the others join it
 * @param choam      the settings of CHOAM
 * @param viewGossip the time between two gossip rounds of Fireflies
 * @param nonce      tells this group from another one of the same members
 * @author hal.hildebrand
 */
public record GroupPlan(List<Site> sites, ChoamSettings choam, Duration viewGossip, Digest nonce) {

    public GroupPlan {
        sites = List.copyOf(sites);
        Objects.requireNonNull(choam, "choam");
        Objects.requireNonNull(viewGossip, "viewGossip");
        Objects.requireNonNull(nonce, "nonce");
    }

    /**
     * @param endpoint  the host and port the others call
     * @param inception the first event of the node's identity, by which the others check its signatures
     */
    public record Site(String endpoint, byte[] inception) {

        InceptionEvent event() {
            try {
                return (InceptionEvent) ProtobufEventFactory.from(KeyEvent_.parseFrom(inception));
            } catch (IOException e) {
                throw new IllegalArgumentException("Not a key event, for " + endpoint, e);
            }
        }

        public SelfAddressingIdentifier identifier() {
            return (SelfAddressingIdentifier) event().getIdentifier();
        }

        public Digest id() {
            return identifier().getDigest();
        }
    }

    public List<Digest> members() {
        return sites.stream().map(Site::id).toList();
    }

    /** The first events of all identities, by which any node checks what another has signed. */
    KERL.AppendKERL kerl() {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        sites.forEach(site -> kerl.append(site.event()));
        return kerl;
    }
}
