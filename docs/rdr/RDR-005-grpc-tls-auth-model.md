---
title: "gRPC TLS + Authentication Model for Ghost and Balancing Services"
id: RDR-005
type: Security
status: accepted
priority: high
author: hal.hildebrand
reviewed-by: self
created: 2026-05-24
accepted_date: 2026-05-25
related_issues: [Luciferase-va5, RDR-004, RDR-007, Luciferase-ah3]
---

# RDR-005: gRPC TLS + Authentication Model for Ghost and Balancing Services

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.

## Problem Statement

Every gRPC channel in the distributed stack is created with `.usePlaintext()` and no authentication or peer-identity binding:

- `lucien/.../forest/ghost/grpc/GhostServiceClient.java:379` — `.usePlaintext() // For development - use TLS in production`
- `lucien/.../balancing/grpc/BalanceCoordinatorClient.java:461` — same
- `simulation/.../distributed/network/GrpcBubbleNetworkChannel.java:349` — `.usePlaintext() // For testing; use TLS in production`

Plaintext gRPC means: (a) traffic is unencrypted and tamperable on the wire; (b) any process that can reach the port can call ghost-exchange and balance-coordination RPCs with no credential; (c) there is no binding between an RPC caller and a known cluster member. For a system whose whole point is distributed spatial coordination across processes, this is an unauthenticated control plane.

The "use TLS in production" comments acknowledge the gap but there is no production path: no cert provisioning, no trust store, no peer-identity check. This RDR must decide the **auth model** (not just "turn on TLS"), because the mechanism choice (mTLS vs. token vs. Fireflies-derived identity) drives cert/secret distribution, rotation, and how an RPC is bound to a cluster member.

## Context

### Background

Flagged HIGH in the 360-review (T2 `luciferase/360-review-2026-05-23-summary`, `review-finding-security/grpc-auth`). Deferred from Tranche D-1 because it is a design decision spanning three modules and intersecting the Delos/Fireflies membership layer the project already uses for view management.

The project already has a membership/identity substrate: **Fireflies** (Delos) provides authenticated cluster views (see CLAUDE.md "Fireflies Virtual Synchrony"; `FirefliesViewMonitor`, `FirefliesMembershipView`). Delos ships certificate-backed member identities. This is the most promising basis for peer identity rather than inventing a parallel auth scheme.

### Technical Environment

- **Modules**: `lucien` (ghost + balancing gRPC clients/servers), `simulation` (bubble network channel), `grpc` (proto defs)
- **Key files**:
  - `lucien/.../forest/ghost/grpc/GhostServiceClient.java:379` and the corresponding `GhostServiceImpl`/server builder
  - `lucien/.../balancing/grpc/BalanceCoordinatorClient.java:461` and its server
  - `simulation/.../distributed/network/GrpcBubbleNetworkChannel.java:349`
  - `grpc/` — protobuf service definitions
- **Identity substrate**: Delos `fireflies` + `memberships` artifacts (already dependencies of `simulation`); certificate-backed member identities.
- **Related**: RDR-004 (VoN transport hardening) — shares the "what is the trust boundary / peer identity" question and should be sequenced together; D7/RDR-007 (lucien-distributed split) will relocate these gRPC clients, so the auth wiring should land in a way that survives that move.

## Approach

> Candidate directions below; resolved by research (see [Research Findings](#research-findings)) into the recommendation that follows.

1. **Inventory the gRPC surface** — enumerate every server/client builder and RPC, and which run cross-process vs in-process (`InProcessServerBuilder` test usages should stay plaintext).
2. **Auth model decision** — primary candidates:
   - **mTLS with Fireflies/Delos certificates**: reuse the existing member certs as gRPC transport credentials; peer identity = cert subject = cluster member. Strongest binding; leverages existing PKI.
   - **Token / bearer-credential**: simpler to wire but needs a token issuer + rotation; weaker peer binding.
   - **Channel credentials + server interceptor** that validates the caller against the current Fireflies view.
3. **Cert/secret distribution + rotation** — how members obtain and refresh credentials; tie to Delos lifecycle.
4. **In-process / test carve-out** — keep `InProcessServerBuilder` and CI plaintext for tests without weakening production (profile/config gate, not code-branch on an env var).
5. **Sequencing with RDR-007** — land the auth wiring so the lucien→lucien-distributed module split doesn't have to redo it.

### Recommended direction (pending gate)

**Two-layer model: mTLS using Delos member certificates at the transport layer + a Fireflies-view `ServerInterceptor` for authorization.** Reject the token/bearer option — it requires a net-new issuer and rotation infrastructure for *weaker* peer binding, when the project already ships a certificate-backed identity substrate.

- **Transport layer (mTLS).** Build `TlsServerCredentials` / `TlsChannelCredentials` from the local member's `CertificateWithPrivateKey` (Delos), requiring client certificates. **There is no shared CA**, so the TLS layer cannot CA-pin; it accepts structurally-valid certs (the Delos `CertificateValidator.NONE` no-op) and defers the *real* trust decision to the interceptor.
- **Authorization layer (`FirefliesAuthInterceptor`) *[no class of this name exists; implemented as `PeerAuthInterceptor` in `common`, with the Fireflies policy in `FirefliesPeerVerifier`, see the implementation note below]* — must CRYPTOGRAPHICALLY VERIFY, not string-match.** ⚠️ **This is the security crux and the original design was forgeable.** `Member.getMemberIdentifier(X509Certificate)` is a *pure DN parser* — it decodes the `UID` field from the cert's X500 DN and hashes it, with **no signature check**. Member `Digest`s are *public* in a KERI system. So "accept any structurally-valid cert at TLS, then check `getMemberIdentifier(cert) ∈ view`" authenticates **nothing**: an attacker mints a self-signed cert carrying a legitimate member's `Digest` as its DN UID, passes the no-op TLS validator, and the interceptor's membership lookup admits it. The interceptor MUST instead cryptographically prove the peer holds the private key the member identifier commits to. Delos provides the binding: `ControlledIdentifier.provision(...)` signs the provisioned cert with the member's controlled (KERI-anchored) key. The interceptor must therefore, per inbound peer cert: (1) parse the candidate member `Digest` from the DN UID; (2) confirm that `Digest` is in the current Fireflies view; **and (3) verify the cert's signature against that member's committed public key obtained from the KERL** (or, equivalently, verify the cert against the presenter's own committed key to prove key-possession). Reject if any step fails. Peer identity = cryptographically-verified cluster member — the binding the problem statement requires. **The exact key-material source for step (3) (local KERL lookup vs. presenter-key verification) is a pre-implementation spike deliverable** (see below).
- **Test carve-out (no env-var branch).** Add an optional `ChannelCredentials` / `ServerCredentials` constructor parameter to each client/manager, defaulting to `InsecureChannelCredentials.create()` / `InsecureServerCredentials.create()`. In-process balancing tests are unaffected; only `CommitteeP2PIntegrationTest` (a real Netty test) needs the cred gate.
- **Placement + sequencing (RDR-007-proof; reconciled with RDR-007).** Put the shared `GrpcCredentialFactory` + `FirefliesAuthInterceptor` *[no class of this name exists; `PeerAuthInterceptor`]* in the **`common`** module (already transitive to both `lucien` and `simulation`). These helpers have no `lucien` dependency, so they land **independently, at any time**. The **per-client credential wiring** (replacing each `.usePlaintext()`) waits until **after** the RDR-007 module move (`move-then-auth`), so the change lands once in the permanent home (`lucien-distributed`) rather than being made in `lucien` and then relocated. This supersedes the earlier "land auth before the move" framing and matches RDR-007's resolution; it will be recorded in this RDR's Decision section at accept.
- **Convergence with RDR-004.** If VoN transport migrates to gRPC (RDR-004 Direction B), it inherits this exact mTLS + interceptor model — **one peer-identity mechanism across both the VoN data path and the control plane.** Strong reason to pair RDR-004-B and RDR-005.

> **Pre-implementation spike required** before locking the Decision: (a) prove the cert-reachability workaround — thread the `ControlledIdentifierMember` from the `View` construction site to the credential factory, since `View.Node` does not expose it publicly; (b) **prove the interceptor's cryptographic peer verification** — establish the key-material source (local KERL public-key lookup keyed by member `Digest`, vs. verifying the presented cert against the presenter's own committed key) and demonstrate that a forged cert (legit member `Digest` in the DN UID, attacker key) is **rejected**. Credential **rotation** is also open (Delos provisions certs on demand with caller-chosen validity and no auto-rotation hook) and is a **hard blocker on the "Inc 7+" milestone** tracked by bead **`Luciferase-ah3`**, not on this gate.

## Research Findings

> Code + dependency investigation 2026-05-25 (`codebase-deep-analyzer`, Delos inspected via Serena `search_deps`). Full detail in T2 `luciferase_rdr/005-research-1`.

1. **gRPC surface is entirely cross-process in production.** Servers: `GhostCommunicationManager.java:107` (`ServerBuilder.forPort`), `GrpcBubbleNetworkChannel.java:84` (`NettyServerBuilder.forPort`). Clients (all `.usePlaintext()`): `GhostServiceClient.java:378`, `BalanceCoordinatorClient.java:460`, `GrpcBubbleNetworkChannel.java:348`. `BalanceCoordinatorServer` has no production builder (test-only in-process). All production builders need real credentials.
2. **Delos cert + private key exist but aren't reachable through `View.Node`'s public API.** `ControlledIdentifierMember.getCertificateWithPrivateKey(Instant, Duration, SignatureAlgorithm)` → `CertificateWithPrivateKey.getX509Certificate()` / `getPrivateKey()`, but `View.Node.wrapped` (the `ControlledIdentifierMember`) is private with no getter. Workaround without a Delos change: retain the `ControlledIdentifierMember` reference at `View` construction and feed it to a credential factory. **No shared CA** — certs are provisioned on demand via KERI/KERL; trust must be "cert DN UID → member id in view," not CA pinning.
3. **View-based authorization is feasible but membership lookup ALONE is forgeable.** `FirefliesMembershipView.getMembers()` (`:62`) yields the member set (`Member.getId()` → `Digest`). The static `Member.getMemberIdentifier(X509Certificate)` **only parses** the `UID` from the cert's X500 DN and hashes it — **it performs no signature verification**, and the available TLS validator (`CertificateValidator.NONE`) is a no-op. Since member `Digest`s are public in KERI, a `getMemberIdentifier(cert) ∈ view` check authenticates nothing (any self-signed cert bearing a member's `Digest` passes). The `ServerInterceptor` must additionally verify the cert's signature against the member's KERI-committed key — the cert is signed by the member's controlled key via `ControlledIdentifier.provision(...)`. Not yet implemented anywhere.
4. **Test carve-out is clean.** In-process balancing tests (`BalanceCoordinatorIntegrationTest.java:60-68`, `Phase4E2ETest.java:561-565`) need zero change; only `CommitteeP2PIntegrationTest.java:75,93` (real Netty) needs the cred gate. An optional credentials constructor param defaulting to insecure gates production vs test without an env-var code branch.
5. **RDR-007 split is known.** `GhostServiceClient`, `GhostCommunicationManager`, `BalanceCoordinatorClient`, `BalanceCoordinatorServer` move to `lucien-distributed`; `GrpcBubbleNetworkChannel` and `CommitteeServiceImpl` stay in `simulation`. Shared auth helpers belong in `common` to survive the move.

## Open Questions

- ~~Can Delos/Fireflies member certificates be used directly as gRPC `TlsChannelCredentials` / `TlsServerCredentials`?~~ **Resolved (with a caveat):** Yes — `ControlledIdentifierMember.getCertificateWithPrivateKey(...)` yields an `X509Certificate` + `PrivateKey`. Caveat: it isn't reachable through `View.Node`'s public API (private `wrapped` field), so the reference must be threaded from the `View` construction site. Spike to confirm.
- ~~Is there a deployment where these services are reachable outside a trusted subnet (raising urgency)?~~ **Partially resolved:** Not yet found in code, but the control plane is unauthenticated *regardless* of subnet — any process reaching the port can call ghost/balance RPCs. Urgency is intrinsic, not deployment-gated. (Mirrors RDR-004's "Inc 7+" exposure trajectory.)
- ~~Should the bubble network channel (simulation) and the ghost/balancing channels (lucien) share one credential mechanism, or do they have different trust boundaries?~~ **Resolved:** Share one mechanism — all are cross-process cluster RPCs whose peers are Fireflies members. Shared helpers (`GrpcCredentialFactory` + `FirefliesAuthInterceptor` *[no class of this name; `PeerAuthInterceptor`]*) live in `common`.
- ~~How do tests run without real certs — in-process transport, a dev credential, or a test profile?~~ **Resolved:** Optional credentials constructor param defaulting to `Insecure*Credentials.create()`. In-process tests unaffected; only `CommitteeP2PIntegrationTest` (real Netty) needs the gate. No env-var branch.

**New open question from research:** Credential **rotation** — Delos provisions certs on demand with caller-chosen validity and exposes no auto-rotation hook. The rotation strategy (validity window, re-provision trigger, channel rebuild on rotation) must be settled before implementation.

## Decision

Accepted 2026-05-25 (gate PASSED, self-reviewed). The two-layer model in [Recommended direction](#recommended-direction-pending-gate) is locked:

1. **mTLS using Delos member certificates** (token/bearer rejected — weaker binding for more infrastructure). `TlsServerCredentials`/`TlsChannelCredentials` built from the local member's `CertificateWithPrivateKey`, threaded from the `View` construction site.
2. **Authorization via `FirefliesAuthInterceptor` *[`PeerAuthInterceptor` in the code]* that cryptographically verifies** the peer cert's signature against the member's KERI-committed public key from the KERL, then checks the member `Digest` is in the current Fireflies view. A DN-UID string match alone is **forbidden** — it is forgeable.
3. **Helpers (`GrpcCredentialFactory`, `FirefliesAuthInterceptor` *[`PeerAuthInterceptor`]*) live in `common`** and land independently; **per-client credential wiring waits until after the RDR-007 module move** (`move-then-auth`).
4. **Test carve-out:** optional credentials constructor param defaulting to `Insecure*Credentials.create()`; in-process tests unaffected.

> **Implementation note (2026-05-25, refinement — security model unchanged).** Realized at implementation that `common` is a pure leaf depended on by every module and sits *below* `simulation`, so it cannot reach the Delos Fireflies/KEL bridges and would force the heavy Delos KERI stack into the leaf for all consumers. To avoid that, `common` carries only `grpc-api` and holds the auth **mechanism** — `GrpcCredentialFactory`, a `PeerVerifier` SPI, and a generic `PeerAuthInterceptor` (extracts the peer cert from the TLS session, delegates accept/reject to the injected verifier, closes `UNAUTHENTICATED` otherwise). The Delos/Fireflies verification **policy** (`FirefliesPeerVerifier`: parse member `Digest` → KERL signature check → view membership) and the load-bearing forged-cert-rejection spike are implemented where Delos already lives (`simulation`, later `lucien-distributed`). This is dependency inversion, not a change to the two-layer mTLS + cryptographically-verified-identity decision; it keeps the leaf clean and is reconciled with RDR-007.

> **Implementation note (2026-12-20, Luciferase-va5 and Luciferase-06ujn; security model and decision unchanged).** (1) *Transport.* Delos member certificates are Ed25519 (`FirefliesGrpcSecurity.forMember` requests `SignatureAlgorithm.DEFAULT`; Delos offers Ed25519, Ed448 and BLS12-381, no EC). grpc-netty-shaded's bundled BoringSSL cannot present an Ed25519 certificate from a `KeyManager`: the handshake fails with `TLSV1_ALERT_INTERNAL_ERROR` on both sides. `lucien-distributed`'s `TlsTransport` therefore reads the key managers, trust managers and client-auth mode out of the same portable `TlsServerCredentials`/`TlsChannelCredentials` that Decision 1 names and builds a netty `SslContext` on the JDK TLS provider, pinned to TLS 1.3 and 1.2. `grpc-netty-shaded` is a compile dependency of `lucien-distributed` for this, and `simulation` depends on `lucien-distributed` at compile scope. A test asserts the standard builders still fail on Ed25519 certificates; when it turns red, `TlsTransport` can be retired. The throughput of the JDK provider against BoringSSL on the larger sync messages is not measured. RDR-023 proved the handshake over shaded netty with non-Ed25519 certificates; the Ed25519 case it did not cover is the one this transport exists for. (2) *Test carve-out revised.* The credential-less constructors of `GhostCommunicationManager`, `GhostServiceClient` and `BalanceCoordinatorClient` are removed and `null` credentials are refused. Plaintext is an explicit opt-out, logged at WARN (`ServerAuth.insecure()`, `GrpcCredentialFactory.insecureChannel()`), and `ServerAuth` refuses secure credentials without an interceptor. This supersedes "defaulting to `Insecure*Credentials`" in Recommended direction (Test carve-out), Research Finding 4, Open Question 4 and Decision 4. (3) *Activation.* `FirefliesGrpcSecurity.forMember` (`simulation`) builds the server credentials, the verifying interceptor and the verifying channel credentials from the `View`'s member; `GrpcCredentialFactory.mtlsChannel(key, cert, PeerVerifier)` verifies the server; the two-argument `mtlsChannel` trusts any server and is deprecated. `BalanceCoordinatorServer.buildServer` is the Balance host (Research Finding 1 said it had none). `GrpcBubbleNetworkChannel`, the third server of the RDR-013 inventory, uses `TlsTransport` and the same credentials when its credentials are set. (4) *Revocation and its window.* There is no revocation except leaving the active view, and a certificate stays valid until its `validFor` ends for as long as its member is active. A server rejects a departed member's next call at once, because the interceptor runs on every call. A client built by `TlsTransport.channelBuilder` re-runs the verifier over the certificate of the server that last answered before it sends each call (`ServerReverifyingInterceptor`), refuses a server that left the view with `UNAVAILABLE` on its next call whether or not that server closes the connection, and drops the connection, then refuses every call for two seconds, longer than the client's TLS session timeout, so the redial is a full handshake that verifies whatever answers and cannot resume a session that skips the verifier; an open stream is rechecked on its messages once a second. The first call on a new connection has no remembered certificate and rests on that connection's handshake. A server built by `TlsTransport` also closes each connection after five minutes (gRPC adds about 10% jitter) and allows 30 seconds for calls in flight, so a stream ends with `UNAVAILABLE` after about 5.5 minutes and the caller must restart it. The client keeps TLS sessions for one second only, because JDK session resumption skips the trust manager; each reconnect after that costs a full Ed25519 handshake and one verifier call. (5) *Rank.* A sender that is not an active member cannot inject a rank; a claimed rank must be in range; a rank is not bound to the authenticated member, so any active member may claim any rank in range; binding a rank to an identity is part of the identity and certificate work in Luciferase-ah3. Every rank a request carries is range-checked: the `requester_rank` or `initiator_rank` of each unary request, `ViolationBatch.responder_rank` and each `BalanceViolation.source_rank`, `GhostElement.owner_rank` on the ghost stream, and the `refinements_per_rank` keys on the balance stream. (6) *Reach.* No production code constructs `GhostCommunicationManager`, `GhostServiceClient`, `BalanceCoordinatorClient`, `GrpcBalanceExchange`, `GrpcGhostChannel`, `GhostSyncVONIntegration` or a `View`, and nothing in `src/main` calls `BalanceCoordinatorServer.buildServer`, so no production path is secured by this yet. `GrpcBubbleNetworkChannel` is built in `src/main` only by three example mains (`TwoNodeExample`, `SimpleCapacityNode`, `SimpleMigrationNode`), all in plaintext; no production code sets its credentials. A certificate is minted once and `FirefliesPeerVerifier` fails closed when it expires, with no rotation (Luciferase-ah3). A peer outside the local active view is rejected too, so two nodes can briefly refuse each other while their views converge.

**Pre-implementation spike (load-bearing, must complete before close):** (a) prove cert reachability by threading `ControlledIdentifierMember`; (b) prove the interceptor's cryptographic verification rejects a forged cert and fix the key-material source (local KERL lookup vs. presenter-key verification).

## Consequences

- **Positive:** converts an unauthenticated control plane into a cryptographically peer-verified one reusing the existing KERI/Fireflies identity substrate — no parallel PKI/token issuer; one identity model shared with RDR-004 Direction B.
- **Cost / risk:** the no-CA model places the entire trust burden on the KERL binding and the interceptor's signature check — the spike must demonstrate forgery rejection before any production wiring. Credential **rotation** is unresolved (Delos has no auto-rotation hook) and is a **hard blocker on Inc 7+** (`Luciferase-ah3`), not on this acceptance.
- **Sequencing:** gated behind RDR-007's module move for the per-client wiring; common helpers can proceed immediately.
