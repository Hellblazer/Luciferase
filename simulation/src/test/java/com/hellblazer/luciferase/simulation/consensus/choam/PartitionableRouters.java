/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.Constants;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static com.hellblazer.delos.cryptography.QualifiedBase64.digest;

/**
 * Delos in-process routers with a network that can be split: a call between members on different sides is refused as
 * unavailable, in both directions, for Fireflies and CHOAM alike, since both run on these routers.
 *
 * @author hal.hildebrand
 */
final class PartitionableRouters implements ClusterRouters {

    private volatile Set<Digest> side = Set.of();

    /** Split the network: these members on one side, everyone else on the other. */
    void split(Collection<Digest> oneSide) {
        side = Set.copyOf(oneSide);
    }

    void heal() {
        side = Set.of();
    }

    /** Whether the split keeps these two members from calling each other. */
    boolean separates(Digest from, Digest to) {
        var current = side;
        return current.contains(from) != current.contains(to);
    }

    @Override
    public Router router(String prefix, ControlledIdentifierMember member, ServerInterceptor held) {
        var to = member.getId();
        var cache = ServerConnectionCache.newBuilder().setTarget(200);
        ServerInterceptor cut = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                var from = headers.get(Constants.METADATA_CLIENT_ID_KEY);
                if (from != null && separates(digest(from), to)) {
                    call.close(Status.UNAVAILABLE.withDescription("the network is split"), new Metadata());
                    return new ServerCall.Listener<ReqT>() {
                    };
                }
                return next.startCall(call, headers);
            }
        };
        return new LocalServer(prefix, member).router(cache, RouterImpl::defaultServerLimit, null, List.of(held, cut), null,
                                                      null);
    }
}
