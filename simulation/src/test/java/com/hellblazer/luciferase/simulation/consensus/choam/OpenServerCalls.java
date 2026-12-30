/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(OpenServerCalls.class);

    private final Set<Held<?, ?>> open = ConcurrentHashMap.newKeySet();

    /**
     * End every call that is still open. The routers are closed first, so no new call arrives.
     *
     * @return the method of each call ended
     */
    List<String> end() {
        var ended = List.copyOf(open);
        ended.forEach(Held::end);
        var methods = ended.stream().map(call -> call.getMethodDescriptor().getFullMethodName()).toList();
        if (!methods.isEmpty()) {
            // also on a close that succeeds: which handlers were left open is otherwise never seen
            log.warn("Ended {} server calls still open as the cluster closed: {}", methods.size(), methods);
        }
        return methods;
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
