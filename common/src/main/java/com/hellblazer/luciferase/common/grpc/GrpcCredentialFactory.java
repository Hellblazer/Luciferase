/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.common.grpc;

import io.grpc.ChannelCredentials;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ServerCredentials;
import io.grpc.TlsChannelCredentials;
import io.grpc.TlsServerCredentials;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.Optional;

/**
 * Builds gRPC transport credentials for the distributed control plane (RDR-005).
 * <p>
 * The mTLS credentials present the local cluster member's certificate and require a client certificate,
 * but <b>trust any structurally-valid certificate at the TLS layer</b>: there is no shared CA — member
 * certificates are provisioned on demand via the KERI/KERL substrate. The real, cryptographic
 * peer-identity decision is deferred to {@link PeerAuthInterceptor} plus an injected {@link PeerVerifier}
 * (KERL signature check + Fireflies view membership). Trusting all certs here is therefore intentional
 * and safe <em>only</em> when the interceptor is installed on the server.
 * <p>
 * Tests that do not exercise the auth path should use {@link #insecureServer()} / {@link #insecureChannel()}
 * (plaintext) rather than branching production code on an environment variable.
 *
 * @author hal.hildebrand
 */
public final class GrpcCredentialFactory {

    private GrpcCredentialFactory() {
    }

    /**
     * Server credentials presenting {@code certificate}/{@code key} and requiring (but not CA-validating)
     * a client certificate, so {@link PeerAuthInterceptor} can verify it.
     * <p>
     * <b>WARNING — must be paired with {@link PeerAuthInterceptor}.</b> These credentials require a client
     * certificate but trust <em>any</em> certificate at the TLS layer (no shared CA). Used without the
     * interceptor, the resulting server is encrypted but <b>UNAUTHENTICATED</b> — it admits any caller that
     * presents any certificate. Prefer {@link #serverAuth(PrivateKey, X509Certificate, PeerVerifier)}, which
     * returns the credentials and a matching interceptor together so the two cannot be separated by mistake.
     */
    public static ServerCredentials mtlsServer(PrivateKey key, X509Certificate certificate) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(certificate, "certificate");
        return TlsServerCredentials.newBuilder()
                                   .keyManager(keyManagers(key, certificate))
                                   .trustManager(ACCEPT_ANY_CERT)
                                   .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                                   .build();
    }

    /**
     * Channel credentials presenting {@code certificate}/{@code key} for mutual TLS.
     * <p>
     * <b>WARNING — no client-side server-identity check.</b> Like the server side there is no shared CA, so
     * this channel trusts <em>any</em> server certificate at the TLS layer. Authorization is currently
     * enforced only at the server (the server verifies the client). The client therefore has no
     * cryptographic assurance that the endpoint it dialed is a real cluster member — it relies on the
     * endpoint address being trusted (e.g. resolved from the Fireflies view). Symmetric client-side
     * verification is {@link #mtlsChannel(PrivateKey, X509Certificate, PeerVerifier)}; use this overload only
     * where "encrypt + present my identity" is enough, not "authenticate the server."
     *
     * @deprecated this channel encrypts and presents an identity but accepts any server; a client built on it can be
     *             answered by whatever listens at the address. Use
     *             {@link #mtlsChannel(PrivateKey, X509Certificate, PeerVerifier)}.
     */
    @Deprecated
    public static ChannelCredentials mtlsChannel(PrivateKey key, X509Certificate certificate) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(certificate, "certificate");
        return TlsChannelCredentials.newBuilder()
                                    .keyManager(keyManagers(key, certificate))
                                    .trustManager(ACCEPT_ANY_CERT)
                                    .build();
    }

    /**
     * Channel credentials presenting {@code certificate}/{@code key} for mutual TLS that also <b>verify the server</b>:
     * the TLS handshake fails unless {@code serverVerifier} vouches for the certificate the server presents. With a
     * {@link PeerVerifier} that proves key-possession for a current cluster member (the Fireflies verifier), the
     * client knows the endpoint it dialed is a member, not whatever answers at that address.
     * <p>
     * Prefer this over {@link #mtlsChannel(PrivateKey, X509Certificate)}, which trusts any server certificate.
     * <p>
     * The verifier runs at each handshake. Carried by these credentials alone it does not run again while a connection
     * stays open; a channel built by {@code TlsTransport.channelBuilder} also re-verifies the server before each call
     * ({@link ServerReverifyingInterceptor}). A client built from these credentials on a plain gRPC builder is checked
     * at the handshake only.
     */
    public static ChannelCredentials mtlsChannel(PrivateKey key, X509Certificate certificate,
                                                 PeerVerifier serverVerifier) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(certificate, "certificate");
        Objects.requireNonNull(serverVerifier, "serverVerifier");
        return TlsChannelCredentials.newBuilder()
                                    .keyManager(keyManagers(key, certificate))
                                    .trustManager(new VerifyingServerTrustManager(serverVerifier))
                                    .build();
    }

    /**
     * The verifier that {@link #mtlsChannel(PrivateKey, X509Certificate, PeerVerifier)} put behind a channel's trust
     * manager, or empty for credentials that do not verify the server (plaintext, or the deprecated trust-any
     * overload). The transport builder uses it to re-verify the server on each call
     * ({@link ServerReverifyingInterceptor}).
     */
    public static Optional<PeerVerifier> serverVerifier(ChannelCredentials credentials) {
        if (credentials instanceof TlsChannelCredentials tls) {
            for (var trustManager : tls.getTrustManagers()) {
                if (trustManager instanceof VerifyingServerTrustManager verifying) {
                    return Optional.of(verifying.verifier);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The two halves of server-side mTLS auth that must always be used together: the transport
     * {@link ServerCredentials} and the {@link PeerAuthInterceptor} that actually authenticates peers.
     */
    public record ServerAuth(ServerCredentials credentials, PeerAuthInterceptor interceptor) {

        /**
         * The interceptor may be {@code null} only for {@link InsecureServerCredentials} (the explicit plaintext
         * opt-out, {@link #insecure()}). Any other credentials without an interceptor would be an encrypted but
         * unauthenticated server, so that combination is refused at construction.
         */
        public ServerAuth {
            Objects.requireNonNull(credentials, "credentials");
            if (interceptor == null && !GrpcCredentialFactory.isInsecure(credentials)) {
                throw new IllegalArgumentException(
                    "secure server credentials require a PeerAuthInterceptor; use ServerAuth.insecure() to opt out");
            }
        }

        /**
         * The explicit plaintext, unauthenticated opt-out for tests and loopback development. Components that
         * receive it log a warning (RDR-005); production code must use
         * {@link GrpcCredentialFactory#serverAuth(PrivateKey, X509Certificate, PeerVerifier)}.
         */
        public static ServerAuth insecure() {
            return new ServerAuth(InsecureServerCredentials.create(), null);
        }

        /** True when this bundle is plaintext (no transport security, no peer authentication). */
        public boolean isInsecure() {
            return GrpcCredentialFactory.isInsecure(credentials);
        }
    }

    /** True when {@code credentials} are plaintext. */
    public static boolean isInsecure(ServerCredentials credentials) {
        return credentials instanceof InsecureServerCredentials;
    }

    /** True when {@code credentials} are plaintext. */
    public static boolean isInsecure(ChannelCredentials credentials) {
        return credentials instanceof InsecureChannelCredentials;
    }

    /**
     * Build server credentials and the matching {@link PeerAuthInterceptor} as a single unit. This is the
     * recommended way to stand up an authenticated server: it is impossible to obtain the trust-any
     * credentials without also obtaining the interceptor that performs the real verification.
     *
     * @param verifier the cryptographic peer-verification policy (see {@link PeerVerifier})
     */
    public static ServerAuth serverAuth(PrivateKey key, X509Certificate certificate, PeerVerifier verifier) {
        return new ServerAuth(mtlsServer(key, certificate), new PeerAuthInterceptor(verifier));
    }

    /**
     * As {@link #serverAuth(PrivateKey, X509Certificate, PeerVerifier)}, with the interceptor's recheck interval run
     * on {@code clock} instead of the system clock.
     */
    public static ServerAuth serverAuth(PrivateKey key, X509Certificate certificate, PeerVerifier verifier,
                                        com.hellblazer.luciferase.common.time.Clock clock) {
        return new ServerAuth(mtlsServer(key, certificate),
                              new PeerAuthInterceptor(verifier, clock, PeerAuthInterceptor.DEFAULT_RECHECK_NANOS));
    }

    /**
     * Plaintext server credentials for in-process / test transports.
     */
    public static ServerCredentials insecureServer() {
        return InsecureServerCredentials.create();
    }

    /**
     * Plaintext channel credentials for in-process / test transports.
     */
    public static ChannelCredentials insecureChannel() {
        return InsecureChannelCredentials.create();
    }

    /**
     * Adapt an in-memory {@link PrivateKey} + certificate into {@code KeyManager[]} for gRPC's
     * {@code keyManager(KeyManager...)} (grpc-api accepts {@code KeyManager}/PEM, not raw key+cert).
     */
    private static KeyManager[] keyManagers(PrivateKey key, X509Certificate certificate) {
        // Transient in-memory keystore, never persisted. A fixed non-empty password is used for both the
        // key entry and the factory init: empty PKCS12 key-entry passwords are an edge case on some JVMs
        // (J9 / FIPS), whereas a consistent non-empty password is handled uniformly everywhere.
        var password = "luciferase-transient".toCharArray();
        try {
            var keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(null, null);
            keyStore.setKeyEntry("member", key, password, new X509Certificate[] { certificate });
            var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore, password);
            return factory.getKeyManagers();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Unable to build key manager from member certificate", e);
        }
    }

    /**
     * Client-side trust manager that accepts a server certificate only when the injected {@link PeerVerifier}
     * verifies it. Like {@link #ACCEPT_ANY_CERT} it is an {@link X509ExtendedTrustManager} with no endpoint
     * identification (the dialed host is not a trust principal; the verifier decides). It is never used to accept
     * client certificates.
     */
    private static final class VerifyingServerTrustManager extends X509ExtendedTrustManager {
        private final PeerVerifier verifier;

        VerifyingServerTrustManager(PeerVerifier verifier) {
            this.verifier = verifier;
        }

        private void verify(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0 || chain[0] == null) {
                throw new CertificateException("server certificate failed peer verification");
            }
            boolean verified;
            try {
                verified = verifier.verifiedIdentity(chain[0]).isPresent();
            } catch (RuntimeException e) {
                // a verifier that throws is a refusal, and the JDK sees a CertificateException, not an unchecked one
                throw new CertificateException("server certificate failed peer verification: " + e, e);
            }
            if (!verified) {
                throw new CertificateException("server certificate failed peer verification");
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            verify(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
            verify(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
            verify(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certificates are not accepted by a client trust manager");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
            throw new CertificateException("client certificates are not accepted by a client trust manager");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
            throw new CertificateException("client certificates are not accepted by a client trust manager");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    /**
     * Trusts any presented certificate at the TLS layer ON PURPOSE: there is no shared CA, so the
     * cryptographic peer-identity decision is made by {@link PeerAuthInterceptor} + {@link PeerVerifier},
     * not by CA pinning. See RDR-005.
     * <p>
     * This is an {@link X509ExtendedTrustManager} (not a plain {@code X509TrustManager}) specifically so
     * that the {@code SSLEngine}/{@code Socket} overloads — which JSSE uses for endpoint identification —
     * are no-ops. A plain {@code X509TrustManager} is wrapped by JSSE in a manager that ADDS hostname
     * verification on those paths, which rejected legitimate peers whose cert CN ≠ the dialed address
     * (RDR-023: {@code CertificateException: No name matching localhost found}). Disabling hostname
     * verification is correct here: a Delos/KERI member cert encodes cryptographic identity, not network
     * topology, so the dialed host is not a trust principal — peer identity is enforced by the KERL-backed
     * {@link PeerVerifier}, not the cert CN. (RDR-023, accepted 2026-06-13.)
     */
    private static final X509ExtendedTrustManager ACCEPT_ANY_CERT = new X509ExtendedTrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };
}
