/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.Constants;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.protocols.ClientIdentity;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingServerBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static com.hellblazer.delos.cryptography.QualifiedBase64.digest;
import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;

/**
 * Delos routers that talk gRPC over loopback TCP, on ports the system picks, for the decision time measurement of
 * RDR-025 phase 1. Plaintext: the caller's identifier travels in a header, as it does in Delos's in-process
 * {@code LocalServer}. A deployment would use TLS, which this does not measure.
 *
 * @author hal.hildebrand
 */
final class LoopbackGrpcRouters implements ClusterRouters {

    /** Keeps the server that {@link RouterImpl} builds, to learn the port it was given. */
    private static final class CapturingBuilder extends ForwardingServerBuilder<CapturingBuilder> {
        private final ServerBuilder<?> delegate;
        private final PortListener     listener;

        private CapturingBuilder(ServerBuilder<?> delegate, PortListener listener) {
            this.delegate = delegate;
            this.listener = listener;
        }

        @Override
        protected ServerBuilder<?> delegate() {
            return delegate;
        }

        @Override
        public Server build() {
            var server = delegate.build();
            listener.built(server);
            return server;
        }
    }

    private interface PortListener {
        void built(Server server);
    }

    private final Map<String, Server> servers = new ConcurrentHashMap<>();
    private final AtomicLong          calls   = new AtomicLong();

    /** The number of calls a client started. A measurement over gRPC has to have made some. */
    long callsStarted() {
        return calls.get();
    }

    @Override
    public Router router(String prefix, ControlledIdentifierMember from, ServerInterceptor held) {
        var name = prefix + qb64(from.getId());
        var server = new CapturingBuilder(NettyServerBuilder.forAddress(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                                                            .executor(Executors.newVirtualThreadPerTaskExecutor())
                                                            .intercept(held)
                                                            .intercept(identify()), built -> servers.put(name, built));
        var cache = ServerConnectionCache.newBuilder().setTarget(200).setFactory(to -> {
            var peer = servers.get(prefix + qb64(to.getId()));
            return NettyChannelBuilder.forAddress(InetAddress.getLoopbackAddress().getHostAddress(), peer.getPort())
                                      .usePlaintext()
                                      .intercept(announce(from.getId()))
                                      .build();
        });
        return new RouterImpl(from, server, cache, new ClientIdentity() {
            @Override
            public Digest getFrom() {
                return Constants.SERVER_CLIENT_ID_KEY.get();
            }
        });
    }

    private ClientInterceptor announce(Digest from) {
        return new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                                                                       CallOptions options, Channel next) {
                return new SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, options)) {
                    @Override
                    public void start(Listener<RespT> listener, Metadata headers) {
                        calls.incrementAndGet();
                        headers.put(Constants.METADATA_CLIENT_ID_KEY, qb64(from));
                        super.start(listener, headers);
                    }
                };
            }
        };
    }

    private static ServerInterceptor identify() {
        return new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                var id = headers.get(Constants.METADATA_CLIENT_ID_KEY);
                if (id == null) {
                    throw new IllegalStateException("No member id in the call");
                }
                return Contexts.interceptCall(
                Context.current().withValue(Constants.SERVER_CLIENT_ID_KEY, digest(id)), call, headers, next);
            }
        };
    }
}
