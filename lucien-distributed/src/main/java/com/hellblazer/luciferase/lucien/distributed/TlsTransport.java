/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.ManagedChannelBuilder;
import io.grpc.ServerBuilder;
import io.grpc.ServerCredentials;
import io.grpc.TlsChannelCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;

import javax.net.ssl.SSLException;

/**
 * Builds gRPC servers and channels for the ghost and balance services, running TLS on the JDK's TLS provider.
 *
 * <p>Why not {@code Grpc.newServerBuilderForPort(port, credentials)}. That path runs TLS on grpc-netty-shaded's bundled
 * BoringSSL, which cannot present an Ed25519 certificate from a {@code javax.net.ssl.KeyManager}: it maps the
 * handshake to RSA or EC key types only, finds no key, and fails the handshake with {@code TLSV1_ALERT_INTERNAL_ERROR}
 * on both sides. A Delos member certificate is always Ed25519 (Delos offers Ed25519, Ed448 and BLS, no EC). The JDK's
 * provider supports Ed25519 in TLS 1.3. The credentials stay gRPC's portable {@link TlsServerCredentials} and
 * {@link TlsChannelCredentials} (from {@code GrpcCredentialFactory}); this class only reads their key and trust
 * managers into a JDK-provider netty {@code SslContext}.
 *
 * <p>Credentials that are not built from key managers (PEM bytes, plaintext) take the standard gRPC path unchanged.
 *
 * @author hal.hildebrand
 */
public final class TlsTransport {

    private TlsTransport() {
    }

    /**
     * @param port        the port to bind; 0 picks a free port
     * @param credentials server credentials from {@code GrpcCredentialFactory}
     */
    public static ServerBuilder<?> serverBuilder(int port, ServerCredentials credentials) {
        if (credentials instanceof TlsServerCredentials tls && tls.getKeyManagers().size() == 1
            && tls.getTrustManagers().size() == 1) {
            var ssl = SslContextBuilder.forServer(tls.getKeyManagers().getFirst())
                                       .trustManager(tls.getTrustManagers().getFirst())
                                       .clientAuth(clientAuth(tls.getClientAuth()));
            return NettyServerBuilder.forPort(port).sslContext(build(GrpcSslContexts.configure(ssl, SslProvider.JDK)));
        }
        return Grpc.newServerBuilderForPort(port, credentials);
    }

    /**
     * @param target      the endpoint, {@code host:port}
     * @param credentials channel credentials from {@code GrpcCredentialFactory}
     */
    public static ManagedChannelBuilder<?> channelBuilder(String target, ChannelCredentials credentials) {
        if (credentials instanceof TlsChannelCredentials tls && tls.getKeyManagers().size() == 1
            && tls.getTrustManagers().size() == 1) {
            // No endpoint-identification algorithm: the dialed host is not a trust principal (a member certificate
            // names a cryptographic identity, not an address); the trust manager decides (RDR-023).
            var ssl = SslContextBuilder.forClient()
                                       .keyManager(tls.getKeyManagers().getFirst())
                                       .trustManager(tls.getTrustManagers().getFirst())
                                       .endpointIdentificationAlgorithm(null);
            return NettyChannelBuilder.forTarget(target).sslContext(build(GrpcSslContexts.configure(ssl,
                                                                                                    SslProvider.JDK)));
        }
        return Grpc.newChannelBuilder(target, credentials);
    }

    private static ClientAuth clientAuth(TlsServerCredentials.ClientAuth clientAuth) {
        return switch (clientAuth) {
            case NONE -> ClientAuth.NONE;
            case OPTIONAL -> ClientAuth.OPTIONAL;
            case REQUIRE -> ClientAuth.REQUIRE;
        };
    }

    private static io.grpc.netty.shaded.io.netty.handler.ssl.SslContext build(SslContextBuilder builder) {
        try {
            return builder.build();
        } catch (SSLException e) {
            throw new IllegalStateException("Unable to build the TLS context from the supplied credentials", e);
        }
    }
}
