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
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import io.grpc.ChannelCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Secure-by-default checks shared by the ghost and balance gRPC servers and clients (RDR-005, Luciferase-va5).
 *
 * <p>These classes no longer have a credential-less constructor. A caller must pass real credentials
 * ({@link GrpcCredentialFactory#serverAuth} / {@link GrpcCredentialFactory#mtlsChannel}) or opt out in the open with
 * {@link GrpcCredentialFactory.ServerAuth#insecure()} / {@link GrpcCredentialFactory#insecureChannel()}. A
 * {@code null} is refused rather than read as "insecure", and every opt-out is logged at WARN.
 *
 * @author hal.hildebrand
 */
public final class TransportSecurity {

    private static final Logger log = LoggerFactory.getLogger(TransportSecurity.class);

    private TransportSecurity() {
    }

    /**
     * @param component the component being built, for the message
     * @return {@code serverAuth}, logging a warning when it is the plaintext opt-out
     * @throws NullPointerException when {@code serverAuth} is null (a missing argument is not an opt-out)
     */
    public static GrpcCredentialFactory.ServerAuth requireServerAuth(String component,
                                                                    GrpcCredentialFactory.ServerAuth serverAuth) {
        Objects.requireNonNull(serverAuth, component + ": serverAuth is required; pass "
                                           + "GrpcCredentialFactory.serverAuth(...) or, for tests and loopback "
                                           + "development only, ServerAuth.insecure()");
        if (serverAuth.isInsecure()) {
            warnInsecure(component, "server");
        }
        return serverAuth;
    }

    /**
     * @param component the component being built, for the message
     * @return {@code credentials}, logging a warning when they are plaintext
     * @throws NullPointerException when {@code credentials} is null (a missing argument is not an opt-out)
     */
    public static ChannelCredentials requireChannelCredentials(String component, ChannelCredentials credentials) {
        Objects.requireNonNull(credentials, component + ": channel credentials are required; pass "
                                            + "GrpcCredentialFactory.mtlsChannel(...) or, for tests and loopback "
                                            + "development only, GrpcCredentialFactory.insecureChannel()");
        if (GrpcCredentialFactory.isInsecure(credentials)) {
            warnInsecure(component, "client");
        }
        return credentials;
    }

    private static void warnInsecure(String component, String side) {
        log.warn("SECURITY WARNING: {} ({}) was built with PLAINTEXT gRPC and NO peer authentication. Any process "
                 + "that can reach the port can read and write ghost and balance state. This opt-out is for tests "
                 + "and loopback development only (RDR-005).", component, side);
    }
}
