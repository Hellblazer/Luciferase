/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Routers whose calls take longer: each call waits, as it arrives, for the round-trip time that a network would have
 * added, before its handler or the server's concurrency limit sees it. The wait is on the call's own virtual thread, so
 * it takes no CPU and holds up no other call. All of the round trip is on the way in: the caller
 * waits as long as on a real network, and the callee is asked half a round trip later than it would be there.
 * <p>
 * It has to be put on routers whose server runs calls on virtual threads, as Delos's {@code LocalServer} does.
 *
 * @author hal.hildebrand
 */
final class DelayedRouters implements ClusterRouters {

    private final ClusterRouters under;
    private final AtomicLong     delayed = new AtomicLong();
    private volatile Duration    roundTrip;

    DelayedRouters(ClusterRouters under, Duration roundTrip) {
        this.under = under;
        this.roundTrip = roundTrip;
    }

    /** For the calls that arrive from now on. */
    void roundTrip(Duration roundTrip) {
        this.roundTrip = roundTrip;
    }

    /** How many calls have waited. */
    long delayed() {
        return delayed.get();
    }

    @Override
    public Router router(String prefix, ControlledIdentifierMember member, ServerInterceptor held) {
        return under.router(prefix, member, new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                var wait = roundTrip;
                if (!wait.isZero()) {
                    try {
                        Thread.sleep(wait);
                        delayed.incrementAndGet();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        call.close(Status.UNAVAILABLE.withDescription("interrupted on the way"), new Metadata());
                        return new ServerCall.Listener<ReqT>() {
                        };
                    }
                }
                return held.interceptCall(call, headers, next);
            }
        });
    }
}
