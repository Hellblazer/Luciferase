/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import io.grpc.ChannelCredentials;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Turns a Fireflies member's identity into the gRPC credentials of the distributed control plane (RDR-005,
 * Luciferase-va5): the bridge from where a Fireflies {@code View} is constructed to the ghost and balance servers and
 * clients in {@code lucien-distributed}, which know nothing of Delos.
 *
 * <p>The {@link ControlledIdentifierMember} that a {@code View} is built from is the only holder of the member's
 * certificate and private key ({@code View.Node} keeps it private), so the caller that builds the {@code View} hands
 * the same member, the same {@link KERL} (the one given to {@code Verifiers.from(kerl)} for the {@code View}) and the
 * {@link MembershipView} over that {@code View} to {@link #forMember}. It gets back:
 * <ul>
 *   <li>a {@link GrpcCredentialFactory.ServerAuth}: mTLS server credentials that require a client certificate, and a
 *       {@code PeerAuthInterceptor} backed by {@link FirefliesPeerVerifier}, so a call is served only when the peer
 *       cryptographically proves it holds the key the KERL commits to for a member of the <em>active</em> view;</li>
 *   <li>channel credentials presenting the same certificate and verifying the <em>server</em> with the same
 *       verifier at each handshake, and again before each call when the channel is built by {@code TlsTransport}.</li>
 * </ul>
 *
 * <p><b>Revocation and its window.</b> There is no revocation except leaving the active view, and a certificate stays
 * valid until its {@code validFor} ends for as long as its member is active. All figures run from the moment the
 * member leaves the active view, which Fireflies decides and this class does not bound.
 * <ul>
 *   <li>A server rejects the next call of a departed member at once.</li>
 *   <li>A server closes a departed member's open stream, with or without traffic, within 1.25 seconds: the
 *       interceptor verifies each open call again at most once a second, on its messages and on a timer, and a message
 *       that arrives inside that window can still be served. This holds on a server not built by
 *       {@code TlsTransport} too. Separately, a server built by {@code TlsTransport} closes each connection after a
 *       connection age of 5 minutes with the 90% to 110% jitter grpc-netty-shaded applies, plus 30 seconds' grace, so a
 *       stream still open ends 5 to 6 minutes after its connection opened; that is a connection limit and not part of
 *       the window.</li>
 *   <li>A client built on {@code TlsTransport.channelBuilder} refuses a server that left the view on its next call,
 *       whether or not that server closes the connection, and cancels that server's open calls within about a second;
 *       a call that races a refusal can still send its stream-creation frame before it is cancelled. It then refuses
 *       every call for two seconds and invalidates its cached TLS sessions, so it dials again with a full handshake.
 *       The pre-call check follows the server the channel's last call went to: use one channel per server.</li>
 *   <li>The client keeps TLS sessions for one second only, so each reconnect after that pays a full handshake.</li>
 * </ul>
 *
 * <p><b>Rotation.</b> The certificate is minted once, valid for {@code validFor}. Delos has no re-provisioning hook,
 * so a long-lived process must call {@link #forMember} again before the window ends and rebuild its servers and
 * channels with the result. Until then an expired certificate is rejected by every peer's verifier, which fails
 * closed. This is the open credential-rotation work that gates the loopback removal tracked by
 * {@code Luciferase-ah3}.
 *
 * @author hal.hildebrand
 */
public final class FirefliesGrpcSecurity {

    /** Back-dating of the certificate's start, so a peer whose clock is slightly behind does not see it as not yet valid. */
    static final Duration CLOCK_SKEW_ALLOWANCE = Duration.ofMinutes(1);

    /**
     * The credentials one member uses on the distributed control plane.
     *
     * @param serverAuth         credentials and verifying interceptor for the member's gRPC servers
     * @param channelCredentials credentials for the member's outbound channels, verifying the server
     * @param certificate        the member certificate both are built from
     */
    public record MemberTransport(GrpcCredentialFactory.ServerAuth serverAuth, ChannelCredentials channelCredentials,
                                  X509Certificate certificate) {
    }

    private FirefliesGrpcSecurity() {
    }

    /**
     * @param member   the member the {@code View} was constructed from
     * @param kerl     the key event log that anchors every member's committed key
     * @param view     the membership view over that {@code View}; only its <em>active</em> members are admitted, so an
     *                 evicted node's still-valid certificate is rejected
     * @param clock    the time source for the certificate's validity window, and for the verifier that checks every
     *                 peer certificate (this process's own and its peers') against that window
     * @param validFor how long the certificate is valid, counted from now
     */
    public static MemberTransport forMember(ControlledIdentifierMember member, KERL kerl,
                                            MembershipView<? extends Member> view, Clock clock, Duration validFor) {
        Objects.requireNonNull(member, "member");
        Objects.requireNonNull(kerl, "kerl");
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(validFor, "validFor");

        var from = Instant.ofEpochMilli(clock.currentTimeMillis()).minus(CLOCK_SKEW_ALLOWANCE);
        var provisioned = member.getCertificateWithPrivateKey(from, validFor.plus(CLOCK_SKEW_ALLOWANCE),
                                                              SignatureAlgorithm.DEFAULT);
        var certificate = provisioned.getX509Certificate();
        var key = provisioned.getPrivateKey();

        var verifier = new FirefliesPeerVerifier(kerl, digest -> isActive(view, digest), clock);
        return new MemberTransport(GrpcCredentialFactory.serverAuth(key, certificate, verifier, clock),
                                   GrpcCredentialFactory.mtlsChannel(key, certificate, verifier), certificate);
    }

    private static boolean isActive(MembershipView<? extends Member> view, Digest digest) {
        try (var active = view.activeMembers()) {
            return active.anyMatch(member -> digest.equals(member.getId()));
        }
    }
}
