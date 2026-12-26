/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.MicrometerServerConnectionCacheMetrics;
import com.hellblazer.luciferase.simulation.integration.TestClusterBuilder;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The calls a cluster's in-process servers have not closed yet, so that closing the cluster can end them. Closing a
 * Delos router shuts its server and channels down gracefully, which lets a call in flight run on: one that is never
 * answered ends only at the caller's deadline, 10 s for Ethereal's gossip. Delos has such a path: a handler that throws
 * {@code RejectedExecutionException} is left open ({@code RoutableService.evaluate}).
 *
 * @author hal.hildebrand
 */
final class OpenServerCalls implements ServerInterceptor {

    private final Set<Held<?, ?>> open = ConcurrentHashMap.newKeySet();

    /** The in-process routers of {@link TestClusterBuilder#localRouters}, with their server calls held here. */
    TestClusterBuilder.RouterFactory routers() {
        var metrics = new MicrometerServerConnectionCacheMetrics(new SimpleMeterRegistry());
        return (prefix, member) -> new LocalServer(prefix, member).router(
        ServerConnectionCache.newBuilder().setTarget(200).setMetrics(metrics), RouterImpl::defaultServerLimit, null,
        List.of(this));
    }

    /**
     * End every call that is still open. The routers are closed first, so no new call arrives.
     *
     * @return the method of each call ended
     */
    List<String> end() {
        var ended = List.copyOf(open);
        ended.forEach(Held::end);
        return ended.stream().map(call -> call.getMethodDescriptor().getFullMethodName()).toList();
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        var held = new Held<>(call);
        open.add(held);
        return new SimpleForwardingServerCallListener<>(next.startCall(held, headers)) {
            @Override
            public void onCancel() {
                open.remove(held);
                super.onCancel();
            }
        };
    }

    /**
     * A call that can be closed from the closing thread as well as by its handler: a {@code ServerCall} is not thread
     * safe, and what the handler sends after the call is closed is dropped.
     */
    private final class Held<ReqT, RespT> extends SimpleForwardingServerCall<ReqT, RespT> {
        private boolean closed;

        private Held(ServerCall<ReqT, RespT> call) {
            super(call);
        }

        @Override
        public synchronized void sendHeaders(Metadata headers) {
            if (!closed) {
                super.sendHeaders(headers);
            }
        }

        @Override
        public synchronized void sendMessage(RespT message) {
            if (!closed) {
                super.sendMessage(message);
            }
        }

        @Override
        public synchronized void close(Status status, Metadata trailers) {
            if (!closed) {
                closed = true;
                open.remove(this);
                super.close(status, trailers);
            }
        }

        private void end() {
            close(Status.UNAVAILABLE.withDescription("the cluster is closing"), new Metadata());
        }
    }
}
