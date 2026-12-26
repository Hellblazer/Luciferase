/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.MicrometerServerConnectionCacheMetrics;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.ServerInterceptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.List;

/**
 * Makes the router of one member of a {@link ChoamCluster}. Members that are to reach each other are made with the same
 * prefix. The server of the router must run {@code held} on every call, so that closing the cluster can end the calls
 * no server has closed, see {@link OpenServerCalls}.
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
interface ClusterRouters {

    Router router(String prefix, ControlledIdentifierMember member, ServerInterceptor held);

    /** The in-process router of Delos's own tests. */
    static ClusterRouters local() {
        var metrics = new MicrometerServerConnectionCacheMetrics(new SimpleMeterRegistry());
        return (prefix, member, held) -> new LocalServer(prefix, member).router(
        ServerConnectionCache.newBuilder().setTarget(200).setMetrics(metrics), RouterImpl::defaultServerLimit, null,
        List.of(held));
    }
}
