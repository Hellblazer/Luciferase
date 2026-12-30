/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

// Proto classes - DON'T import to avoid name collisions with domain classes
import com.hellblazer.luciferase.lucien.distributed.migration.proto.BubbleMigrationServiceGrpc;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckRequest;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckResponse;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.MigrationResponse;

// Domain event classes
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.common.concurrent.LoggedTask;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.GrpcServerHardening;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.distributed.TlsTransport;
import com.hellblazer.luciferase.lucien.distributed.TransportSecurity;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import com.hellblazer.luciferase.simulation.events.EntityRollbackEvent;
import com.hellblazer.luciferase.simulation.events.ViewSynchronyAck;

// gRPC
import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Production gRPC-based network channel for inter-bubble communication.
 * Uses gRPC/Netty for real network transport with connection pooling and timeout handling.
 */
public class GrpcBubbleNetworkChannel implements BubbleNetworkChannel, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GrpcBubbleNetworkChannel.class);
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;
    // Bounded retry for transient gRPC failures (Luciferase-0frcy.23). Exponential backoff;
    // a partition outlasting the budget still drops the event (documented on the interface).
    private static final int MAX_RPC_RETRIES = 3;
    private static final long INITIAL_RETRY_BACKOFF_MS = 50;
    /**
     * Consecutive terminal delivery failures (after retries are exhausted) to one node before it is
     * treated as unreachable (Luciferase-0frcy.99). A crashed/partitioned node stays registered, so a
     * pure address-registry liveness check reports it reachable forever; this failure-count gate marks
     * it unreachable so callers stop attempting delivery and can trigger rollback.
     */
    static final int UNREACHABLE_FAILURE_THRESHOLD = 3;
    /** An unreachable node is sent one departure per interval, so that it can show it is back. */
    static final long PROBE_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);
    /**
     * Departures that do not get through are reported at most once per peer per interval at ERROR, and once at WARN,
     * and so are the departures of a peer that the listener here refuses. Lines about the retry itself failing are not
     * held back.
     */
    static final long COMPLAINT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);
    /** How long a departure that was taken is remembered: past the arrival of its last retry. */
    static final long REDELIVERY_WINDOW_NS = TimeUnit.SECONDS.toNanos(30);

    private UUID localNodeId;
    private String localAddress;
    private Server server;
    // Luciferase-3l1b5: track the JVM shutdown hook so it is registered at most once per instance and can be
    // deregistered in close() (was leaked: a new hook added on every initialize(), never removed).
    private volatile Thread shutdownHook;
    private final java.util.concurrent.atomic.AtomicBoolean shutdownHookRegistered =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    // Package-private where a test has to put a send on a path that the network gives no way to choose
    final Map<UUID, ManagedChannel> remoteChannels = new ConcurrentHashMap<>();
    final Map<UUID, String> nodeAddresses = new ConcurrentHashMap<>();
    // Per-node consecutive terminal-failure counter for liveness gating (Luciferase-0frcy.99).
    final Map<UUID, java.util.concurrent.atomic.AtomicInteger> consecutiveFailures = new ConcurrentHashMap<>();
    private final Map<UUID, Throttle> probes = new ConcurrentHashMap<>();
    // Each kind apart: neither a warning nor a refusal here may keep the first failure to send, which the scaling
    // drivers look for, quiet
    private final Map<UUID, Throttle> errors = new ConcurrentHashMap<>();
    private final Map<UUID, Throttle> warnings = new ConcurrentHashMap<>();
    private final Map<UUID, Throttle> refusals = new ConcurrentHashMap<>();
    // Confirmed departures nobody has answered yet: close() answers them
    private final Set<CompletableFuture<Boolean>> pending = ConcurrentHashMap.newKeySet();
    // Sends waiting out the simulated latency, in the order they were made
    private final Queue<DelayedSend> delayedSends = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;
    // Held while a channel is made and while closed is set, so that close() sees every channel there will be
    private final Object channelLock = new Object();
    // Incoming departures taken or being taken, by source, entity and lamportClock, which a retry repeats exactly
    private final Map<String, CompletableFuture<Boolean>> arrivals = new ConcurrentHashMap<>();
    // The ones taken, oldest first, with when they may be forgotten
    private final Deque<Taken> takenArrivals = new ArrayDeque<>();
    // Luciferase-zwyf2: bounded pool. newCachedThreadPool() is unbounded — under a migration/RPC
    // storm it spawns one thread per queued callback with no cap, risking thread/stack OOM. Cap at
    // 2x CPU cores; excess callbacks queue rather than spawning unbounded threads.
    private final ExecutorService executorService =
        Executors.newFixedThreadPool(Math.max(2, Runtime.getRuntime().availableProcessors() * 2));
    // Schedules retry attempts for transient RPC failures (Luciferase-0frcy.23).
    final ScheduledExecutorService retryScheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "grpc-bubble-retry");
            t.setDaemon(true);
            return t;
        });

    /**
     * Transport-security opt-in flag (Luciferase-7wzml.200).
     *
     * <p>Mutual TLS with peer verification (the peer is an active member; ids and ranks in requests
     * are not bound to it, Luciferase-ah3) is set with {@link #setCredentials}; the certificate
     * plumbing is Luciferase-l9dny (coordinates with RDR-005/RDR-013). Until that work is done this flag is the only
     * way to enable the channel: callers must explicitly opt into plaintext rather than
     * silently inheriting an insecure default.
     *
     * <p>Set via {@link #setAllowPlaintext(boolean)} or the constructor overload
     * {@link #GrpcBubbleNetworkChannel(boolean)}.
     */
    private volatile boolean allowPlaintext = false;

    // mTLS with peer verification (Luciferase-l9dny, RDR-023). When serverAuth / channelCredentials are set
    // (via setCredentials), the channel uses mutual-TLS with a PeerAuthInterceptor instead of plaintext, and
    // the allowPlaintext opt-in is bypassed on that side (credentials take precedence). Both sides should be
    // configured together for a working mTLS node. Null = mTLS not configured for that side.
    private volatile GrpcCredentialFactory.ServerAuth serverAuth;
    private volatile ChannelCredentials channelCredentials;

    private volatile EntityDepartureListener departureListener;
    private volatile ViewSynchronyAckListener ackListener;
    private volatile EntityRollbackListener rollbackListener;

    // Optional simulation parameters (for backward compatibility with FakeNetworkChannel)
    private volatile long networkLatencyMs = 0;
    private volatile double packetLossRate = 0.0;
    private final Random lossRandom = new Random();
    private volatile Clock clock = Clock.system();
    // what a channel is built with, so that setClock reaches the channels already cached
    private final Clock channelClock = new DelegatingClock(() -> clock);

    public GrpcBubbleNetworkChannel() {
        // allowPlaintext defaults to false; callers must opt in via setAllowPlaintext(true)
        // or GrpcBubbleNetworkChannel(true) before calling initialize().
    }

    /**
     * Constructor with explicit transport-security opt-in.
     *
     * @param allowPlaintext {@code true} to permit unencrypted plaintext transport.
     *                       Should only be {@code true} in tests or controlled environments
     *                       where TLS is not yet available (see Luciferase-l9dny).
     */
    public GrpcBubbleNetworkChannel(boolean allowPlaintext) {
        this.allowPlaintext = allowPlaintext;
    }

    /**
     * Explicitly opt into plaintext (unencrypted) transport.
     *
     * <p>Must be called before {@link #initialize} if no TLS is configured.
     * Production deployments should not call this method — see Luciferase-l9dny for
     * the mTLS implementation roadmap.
     *
     * @param allowPlaintext {@code true} to permit plaintext; {@code false} (default) to require TLS
     */
    public void setAllowPlaintext(boolean allowPlaintext) {
        this.allowPlaintext = allowPlaintext;
    }

    /**
     * Configure mutual TLS with peer verification (the peer is an active member; ids and ranks in requests are not bound to it, Luciferase-ah3) for migration RPCs (Luciferase-l9dny, RDR-023).
     * <p>
     * Must be called BEFORE {@link #initialize} (server) and before the first outbound send (client). When
     * set, the server installs the {@link GrpcCredentialFactory.ServerAuth}'s (trust-any) mTLS credentials
     * together with its {@code PeerAuthInterceptor} (which cryptographically verifies each peer's certificate
     * identity via the injected {@code PeerVerifier} against the KERL), and outbound channels use the given
     * mutual-TLS {@link ChannelCredentials}. mTLS takes precedence: the plaintext opt-in
     * ({@link #setAllowPlaintext}) is bypassed on whichever side has credentials configured. Both sides
     * should be set together for a working mTLS node.
     * <p>
     * Prefer {@link GrpcCredentialFactory#serverAuth(java.security.PrivateKey, java.security.cert.X509Certificate, com.hellblazer.luciferase.common.grpc.PeerVerifier)}
     * to build {@code serverAuth} — it pairs the trust-any credentials with a verifying interceptor so bare
     * credentials cannot be installed without authentication.
     *
     * @param serverAuth         server credentials + peer-auth interceptor, or {@code null} to leave the
     *                           server on the plaintext-opt-in path
     * @param channelCredentials outbound mutual-TLS channel credentials, or {@code null} to leave the client
     *                           on the plaintext-opt-in path
     */
    public void setCredentials(GrpcCredentialFactory.ServerAuth serverAuth, ChannelCredentials channelCredentials) {
        // Asymmetric config (exactly one side set) is a footgun: the node still fails LOUD — an mTLS server
        // rejects a plaintext client, an mTLS client can't complete a handshake to a plaintext server — but
        // the failure surfaces as a confusing transport-layer UNAVAILABLE far from here. Warn at config time
        // so the misconfiguration is traceable. (No security weakening; both halves fail loud regardless.)
        if ((serverAuth == null) != (channelCredentials == null)) {
            log.warn("setCredentials: only one of serverAuth/channelCredentials is set (serverAuth={}, "
                     + "channelCredentials={}) — asymmetric mTLS config; the unconfigured side will fall back "
                     + "to the plaintext-opt-in gate and inbound/outbound RPCs will fail at the TLS layer. "
                     + "Set both together for a working mTLS node.",
                     serverAuth != null, channelCredentials != null);
        }
        this.serverAuth = serverAuth;
        this.channelCredentials = channelCredentials;
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use; it times the channels' re-verification of a server as well
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
    }

    @Override
    public void initialize(UUID nodeId, String nodeAddress) {
        this.localNodeId = nodeId;

        try {
            // Parse port from address (format: "host:port")
            var port = parsePort(nodeAddress);

            // Build and start the gRPC server. mTLS takes precedence over the plaintext opt-in: when a
            // ServerAuth is configured (Luciferase-l9dny / RDR-023), install its (trust-any) mTLS credentials
            // together with the PeerAuthInterceptor that cryptographically authenticates each peer's
            // certificate identity. Otherwise fall back to the explicit plaintext opt-in.
            ServerBuilder<?> bubbleServerBuilder;
            var auth = this.serverAuth;
            if (auth != null) {
                // TlsTransport, not Grpc.newServerBuilderForPort: Delos member certificates are Ed25519, which the
                // standard builder's BoringSSL cannot present (RDR-005, Luciferase-va5). ServerAuth.insecure() has
                // no interceptor and logs its plaintext warning here.
                TransportSecurity.requireServerAuth("GrpcBubbleNetworkChannel", auth);
                bubbleServerBuilder = TlsTransport.serverBuilder(port, auth.credentials())
                    .addService(new BubbleMigrationServiceImpl())
                    .executor(executorService);
                if (auth.interceptor() != null) {
                    bubbleServerBuilder.intercept(auth.interceptor());
                }
            } else {
                // Server-side plaintext gate (Luciferase-7wzml.200 I1). Mirror the client-side gate in
                // getOrCreateChannel(): both directions must opt in. Passing this gate is an explicit
                // acknowledgement that plaintext is intentional, NOT a security guarantee — configure mTLS
                // via setCredentials(...) for authenticated transport (Luciferase-l9dny).
                if (!allowPlaintext) {
                    throw new IllegalStateException(
                        "Server: transport requires either mTLS (setCredentials(...)) or an explicit "
                        + "plaintext opt-in via setAllowPlaintext(true). Mutual TLS with peer verification (the "
                        + "peer is an active member; ids and ranks in requests are not bound to it, "
                        + "Luciferase-ah3) is Luciferase-l9dny (RDR-023/RDR-005 cert plumbing).");
                }
                bubbleServerBuilder = NettyServerBuilder.forPort(port)
                    .addService(new BubbleMigrationServiceImpl())
                    .executor(executorService);
            }
            // RDR-013 / Luciferase-06ujn: explicit inbound size + metadata bounds (DoS surface) — this is the
            // third production gRPC server (alongside Ghost), enumerated in RDR-005's inventory.
            GrpcServerHardening.applyInboundLimits(bubbleServerBuilder);
            server = bubbleServerBuilder
                .build()
                .start();

            // Store actual address with assigned port
            var actualPort = server.getPort();
            var host = nodeAddress.split(":")[0];
            this.localAddress = host + ":" + actualPort;

            nodeAddresses.put(nodeId, localAddress);
            log.info("gRPC network channel initialized: {} at {}", nodeId, localAddress);

            // Register a JVM shutdown hook exactly once per instance (Luciferase-3l1b5). Without the guard a
            // fresh hook was added on every initialize() and never removed, leaking a Thread per call.
            if (shutdownHookRegistered.compareAndSet(false, true)) {
                shutdownHook = new Thread(() -> {
                    log.info("Shutting down gRPC channel via shutdown hook");
                    try {
                        GrpcBubbleNetworkChannel.this.close();
                    } catch (Exception e) {
                        log.error("Error during shutdown hook", e);
                    }
                });
                Runtime.getRuntime().addShutdownHook(shutdownHook);
            }

        } catch (IOException e) {
            throw new RuntimeException("Failed to initialize gRPC server", e);
        }
    }

    @Override
    public void registerNode(UUID nodeId, String nodeAddress) {
        var previous = nodeAddresses.put(nodeId, nodeAddress);
        consecutiveFailures.remove(nodeId); // whatever failed was the previous registration
        if (previous != null && !previous.equals(nodeAddress)) {
            // The pooled channel goes to the old address; calls in flight on it finish, later ones open a new one.
            // The address is put first, so a channel being made now either reads it or is the one removed here
            var stale = remoteChannels.remove(nodeId);
            if (stale != null) {
                stale.shutdown();
            }
        }
        log.debug("Registered remote node: {} at {}", nodeId, nodeAddress);
    }

    @Override
    public boolean sendEntityDeparture(UUID targetNodeId, EntityDepartureEvent event) {
        return dispatchDeparture(targetNodeId, event, new CompletableFuture<>());
    }

    @Override
    public CompletableFuture<Boolean> sendEntityDepartureConfirmed(UUID targetNodeId, EntityDepartureEvent event) {
        var delivered = new CompletableFuture<Boolean>();
        pending.add(delivered);
        delivered.whenComplete((answer, error) -> pending.remove(delivered));
        // The dispatch reads closed after the add: a close() that it misses finds the future in pending
        if (!dispatchDeparture(targetNodeId, event, delivered)) {
            delivered.complete(false);
        }
        return delivered;
    }

    /**
     * @param delivered completed true once the peer has answered that it took the event; false when it refused or no
     *                  answer came. In the second case it may still have taken it, so a caller that takes the entity
     *                  back can leave two copies.
     * @return false if nothing was dispatched, in which case {@code delivered} is left for the caller
     */
    private boolean dispatchDeparture(UUID targetNodeId, EntityDepartureEvent event,
                                      CompletableFuture<Boolean> delivered) {
        if (closed) {
            warnThrottled(targetNodeId, "Channel closed: departure to node {} not sent", targetNodeId);
            return false;
        }
        if (!isNodeReachable(targetNodeId) && !probeDue(targetNodeId)) {
            warnThrottled(targetNodeId, "Target node {} unreachable", targetNodeId);
            return false;
        }
        if (lost("EntityDepartureEvent", targetNodeId)) {
            return false;
        }

        try {
            var protoEvent = convertToProto(event);

            // Async RPC with bounded transient-failure retry (Luciferase-0frcy.23).
            sendAfterLatency("EntityDepartureEvent", targetNodeId, observer ->
                BubbleMigrationServiceGrpc.newStub(getOrCreateChannel(targetNodeId))
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .initiateMigration(protoEvent, observer),
                r -> {
                    var response = (MigrationResponse) r;
                    if (response.getAccepted()) {
                        log.debug("Migration initiated: {}", response.getEntityId());
                    } else {
                        // "Failed to send" is what the scaling drivers look for in a node's log
                        errorThrottled(targetNodeId, "Failed to send EntityDepartureEvent for {} to {}: the peer refused it",
                                       event.getEntityId(), targetNodeId);
                    }
                    delivered.complete(response.getAccepted());
                },
                () -> delivered.complete(false));

            return true;

        } catch (Exception e) {
            errorThrottled(targetNodeId, "Failed to send EntityDepartureEvent to {}", targetNodeId, e);
            return false;
        }
    }

    /** Whether it is time to try an unreachable node again. Only for a node whose address is known. */
    private boolean probeDue(UUID nodeId) {
        return nodeAddresses.containsKey(nodeId)
               && probes.computeIfAbsent(nodeId, k -> new Throttle()).pass(clock.nanoTime(), PROBE_INTERVAL_NS) >= 0;
    }

    private void errorThrottled(UUID peerId, String message, Object... arguments) {
        var held = errors.computeIfAbsent(peerId, k -> new Throttle()).pass(clock.nanoTime(), COMPLAINT_INTERVAL_NS);
        if (held >= 0) {
            log.error(held == 0 ? message : message + " (" + held + " more since the last report)", arguments);
        }
    }

    private void warnThrottled(UUID peerId, String message, Object... arguments) {
        var held = warnings.computeIfAbsent(peerId, k -> new Throttle()).pass(clock.nanoTime(), COMPLAINT_INTERVAL_NS);
        if (held >= 0) {
            log.warn(held == 0 ? message : message + " (" + held + " more since the last report)", arguments);
        }
    }

    private void refusalThrottled(UUID sourceId, UUID entityId, Exception cause) {
        var held = refusals.computeIfAbsent(sourceId, k -> new Throttle()).pass(clock.nanoTime(), COMPLAINT_INTERVAL_NS);
        if (held >= 0) {
            var more = held == 0 ? "" : " (" + held + " more since the last report)";
            log.error("Error dispatching EntityDepartureEvent of {} from {}" + more, entityId, sourceId, cause);
        }
    }

    /** Say how much was held back since the last report of each peer: nothing else will. */
    private void reportHeld() {
        errors.forEach((peerId, throttle) -> {
            var held = throttle.drain();
            if (held > 0) {
                log.error("Sending to {}: {} more errors since the last report", peerId, held);
            }
        });
        warnings.forEach((peerId, throttle) -> {
            var held = throttle.drain();
            if (held > 0) {
                log.warn("Sending to {}: {} more warnings since the last report", peerId, held);
            }
        });
        refusals.forEach((peerId, throttle) -> {
            var held = throttle.drain();
            if (held > 0) {
                log.error("Departures from {}: {} more not taken since the last report", peerId, held);
            }
        });
    }

    /** Forget the arrivals that no retry can repeat any more. */
    private void forgetOldArrivals() {
        var now = clock.nanoTime();
        synchronized (takenArrivals) {
            while (!takenArrivals.isEmpty() && now - takenArrivals.peekFirst().forgetAt() >= 0) {
                arrivals.remove(takenArrivals.removeFirst().departure());
            }
        }
    }

    private record Taken(String departure, long forgetAt) {
    }

    /** Lets one call through per interval and counts the ones it held. */
    private static final class Throttle {
        private boolean passed;
        private long    last;
        private int     held;

        /** @return -1 to stay quiet, else the number held since the last that was let through */
        synchronized int pass(long now, long interval) {
            if (passed && now - last < interval) {
                held++;
                return -1;
            }
            passed = true;
            last = now;
            return drain();
        }

        /** @return the number held, which is then no longer held */
        synchronized int drain() {
            var count = held;
            held = 0;
            return count;
        }
    }

    /**
     * The first attempt of a send: at once, or once the simulated latency has passed. The caller is not held. The
     * latency applies once to a send, not again to its retries, and not to the peer's answer.
     * <p>
     * A delayed send is made by the retry scheduler when the latency has passed, or by {@link #deliverPending} once
     * the clock says it has, whichever comes first. {@link #close()} drops what is still held.
     *
     * @throws RejectedExecutionException if the send would be delayed and the channel is closed
     */
    @SuppressWarnings("rawtypes")
    private void sendAfterLatency(String label, UUID peerId, java.util.function.Consumer<StreamObserver> rpc,
                                  java.util.function.Consumer<Object> onNext, Runnable onGiveUp) {
        var latency = networkLatencyMs;
        if (latency == 0) {
            sendWithRetry(label, peerId, 0, rpc, onNext, onGiveUp);
            return;
        }
        var held = new DelayedSend(clock.currentTimeMillis() + latency, () -> {
            try {
                sendWithRetry(label, peerId, 0, rpc, onNext, onGiveUp);
            } catch (RuntimeException e) {
                errorThrottled(peerId, "Failed to send {} to {}", label, peerId, e);
                onGiveUp.run();
            } catch (Error e) {
                onGiveUp.run();     // the Error is logged by the task around this
                throw e;
            }
        });
        delayedSends.add(held);
        try {
            retryScheduler.schedule(new LoggedTask("Delayed send of " + label + " to " + peerId, log,
                                                   () -> release(held)), latency, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closing) {
            delayedSends.remove(held);
            throw closing;
        }
    }

    /**
     * Make a held send, once: taking it off the queue is the claim. One that falls due once close() has begun is
     * dropped; close() answers a confirmed one with false.
     */
    private void release(DelayedSend held) {
        if (delayedSends.remove(held) && !closed) {
            held.send.run();
        }
    }

    /** Make the held sends whose latency has passed by this channel's clock. */
    @Override
    public void deliverPending() {
        var now = clock.currentTimeMillis();
        for (var held : delayedSends) {
            if (now - held.dueMs >= 0) {
                release(held);
            }
        }
    }

    /** A send waiting out the simulated latency; identified by itself, not by its contents. */
    private static final class DelayedSend {
        final long     dueMs;
        final Runnable send;

        DelayedSend(long dueMs, Runnable send) {
            this.dueMs = dueMs;
            this.send = send;
        }
    }

    /**
     * Dispatch an async unary RPC and retry transient failures (UNAVAILABLE / DEADLINE_EXCEEDED)
     * with exponential backoff up to {@link #MAX_RPC_RETRIES} (Luciferase-0frcy.23). Non-transient
     * failures and exhausted retries are logged at error level and reported to {@code onGiveUp}. The boolean
     * returned by the caller is a queued/dispatched signal only, never a delivery guarantee (see interface javadoc).
     *
     * @param label    human-readable RPC label for logging
     * @param peerId   target/source node id (for logging)
     * @param attempt  current 0-based attempt number
     * @param rpc      invokes the stub method with the supplied response observer
     * @param onNext   handler for a successful response
     * @param onGiveUp run once when the call has failed for good
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void sendWithRetry(String label, UUID peerId, int attempt,
                               java.util.function.Consumer<StreamObserver> rpc,
                               java.util.function.Consumer<Object> onNext, Runnable onGiveUp) {
        StreamObserver<Object> observer = new StreamObserver<>() {
            @Override
            public void onNext(Object response) {
                // Successful delivery: clear the node's consecutive-failure streak (Luciferase-0frcy.99).
                consecutiveFailures.computeIfAbsent(peerId, k -> new java.util.concurrent.atomic.AtomicInteger())
                                   .set(0);
                try {
                    onNext.accept(response);
                } catch (Exception e) {
                    // Luciferase-7wzml.201: log rather than silently swallow — handler exceptions
                    // are not propagated (the observer contract is void) but must not be invisible.
                    log.warn("sendWithRetry onNext handler threw for peer {} (label={})", peerId, label, e);
                }
            }

            @Override
            public void onError(Throwable t) {
                var code = Status.fromThrowable(t).getCode();
                var transient_ = code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED;
                if (transient_ && attempt < MAX_RPC_RETRIES) {
                    long backoff = INITIAL_RETRY_BACKOFF_MS * (1L << attempt);
                    warnThrottled(peerId, "Transient failure sending {} to {} (attempt {}/{}, {}); retrying in {}ms",
                                  label, peerId, attempt + 1, MAX_RPC_RETRIES, code, backoff);
                    try {
                        retryScheduler.schedule(new LoggedTask("Retry of " + label + " to " + peerId, log, () -> {
                            try {
                                sendWithRetry(label, peerId, attempt + 1, rpc, onNext, onGiveUp);
                            } catch (RuntimeException e) {
                                log.error("Failed to send {} to {}: the retry could not be made", label, peerId, e);
                                onGiveUp.run();
                            } catch (Error e) {
                                onGiveUp.run();     // the Error is logged by the task around this
                                throw e;
                            }
                        }), backoff, TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException rejected) {
                        log.warn("Retry scheduler unavailable (shutting down) for {} to {}", label, peerId);
                        onGiveUp.run();
                    }
                } else {
                    // Terminal failure (non-transient, or retries exhausted): bump the node's
                    // consecutive-failure count so isNodeReachable() can mark it unreachable
                    // (Luciferase-0frcy.99).
                    var failures = consecutiveFailures
                        .computeIfAbsent(peerId, k -> new java.util.concurrent.atomic.AtomicInteger())
                        .incrementAndGet();
                    errorThrottled(peerId, "Failed to send {} to {} after {} attempt(s): {} ({}); consecutive failures={}",
                                   label, peerId, attempt + 1, t.getMessage(), code, failures);
                    onGiveUp.run();
                }
            }

            @Override
            public void onCompleted() {
                // Success
            }
        };
        rpc.accept(observer);
    }

    @Override
    public boolean sendViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck event) {
        if (closed) {
            warnThrottled(sourceNodeId, "Channel closed: view synchrony ack to node {} not sent", sourceNodeId);
            return false;
        }
        if (!isNodeReachable(sourceNodeId)) {
            log.warn("Source node {} unreachable", sourceNodeId);
            return false;
        }
        if (lost("ViewSynchronyAck", sourceNodeId)) {
            return false;
        }

        try {
            var protoAck = convertToProto(event);

            // Async RPC with bounded transient-failure retry (Luciferase-0frcy.23).
            sendAfterLatency("ViewSynchronyAck", sourceNodeId, observer ->
                BubbleMigrationServiceGrpc.newStub(getOrCreateChannel(sourceNodeId))
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .acknowledgeViewSynchrony(protoAck, observer),
                r -> log.debug("View synchrony acknowledged: {}",
                    ((com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck) r).getEntityId()),
                () -> { });

            return true;

        } catch (Exception e) {
            log.error("Failed to send ViewSynchronyAck to {}", sourceNodeId, e);
            return false;
        }
    }

    @Override
    public boolean sendEntityRollback(UUID targetNodeId, EntityRollbackEvent event) {
        if (closed) {
            warnThrottled(targetNodeId, "Channel closed: rollback to node {} not sent", targetNodeId);
            return false;
        }
        if (!isNodeReachable(targetNodeId)) {
            log.warn("Target node {} unreachable", targetNodeId);
            return false;
        }
        if (lost("EntityRollbackEvent", targetNodeId)) {
            return false;
        }

        try {
            var protoRollback = convertToProto(event);

            // Async RPC with bounded transient-failure retry (Luciferase-0frcy.23).
            sendAfterLatency("EntityRollbackEvent", targetNodeId, observer ->
                BubbleMigrationServiceGrpc.newStub(getOrCreateChannel(targetNodeId))
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .rollbackMigration(protoRollback, observer),
                r -> log.debug("Rollback completed: {}",
                    ((com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent) r).getEntityId()),
                () -> { });

            return true;

        } catch (Exception e) {
            log.error("Failed to send EntityRollbackEvent to {}", targetNodeId, e);
            return false;
        }
    }

    @Override
    public void setEntityDepartureListener(EntityDepartureListener listener) {
        this.departureListener = listener;
    }

    @Override
    public void setViewSynchronyAckListener(ViewSynchronyAckListener listener) {
        this.ackListener = listener;
    }

    @Override
    public void setEntityRollbackListener(EntityRollbackListener listener) {
        this.rollbackListener = listener;
    }

    @Override
    public void setNetworkLatency(long latencyMs) {
        this.networkLatencyMs = Math.max(0, latencyMs);
        log.debug("Network latency simulation set to {}ms", networkLatencyMs);
    }

    @Override
    public void setPacketLoss(double lossRate) {
        this.packetLossRate = Math.max(0.0, Math.min(1.0, lossRate));
        log.debug("Packet loss simulation set to {}", packetLossRate);
    }

    /** Whether the simulated network loses this send: it is then not dispatched, and the caller is told false. */
    private boolean lost(String label, UUID peerId) {
        if (lossRandom.nextDouble() >= packetLossRate) {
            return false;
        }
        log.debug("Simulated packet loss: {} to {}", label, peerId);
        return true;
    }

    /**
     * Seed the packet-loss draws, so that the same sends are dropped on every run.
     *
     * @param seed RNG seed
     */
    public void setSeed(long seed) {
        lossRandom.setSeed(seed);
    }

    @Override
    public boolean isNodeReachable(UUID nodeId) {
        // Luciferase-0frcy.99: registry presence alone does not mean live — a crashed/partitioned node
        // remains registered. Treat a node as unreachable once it has accumulated
        // UNREACHABLE_FAILURE_THRESHOLD consecutive terminal delivery failures (reset on any success).
        if (!nodeAddresses.containsKey(nodeId)) {
            return false;
        }
        var failures = consecutiveFailures.get(nodeId);
        return failures == null || failures.get() < UNREACHABLE_FAILURE_THRESHOLD;
    }

    /**
     * Re-register a node, clearing any accumulated failure count (Luciferase-0frcy.99). Use when a
     * previously-unreachable node has recovered and should be considered live again.
     *
     * @param nodeId the node to mark reachable again
     */
    public void markNodeRecovered(UUID nodeId) {
        var failures = consecutiveFailures.get(nodeId);
        if (failures != null) {
            failures.set(0);
        }
    }

    @Override
    public int getPendingMessageCount() {
        // only what waits out the simulated latency: gRPC queues the rest itself
        return delayedSends.size();
    }

    /**
     * Get the local address this channel is bound to.
     * @return Local address in format "host:port"
     */
    public String getLocalAddress() {
        return localAddress;
    }

    @Override
    public void close() throws Exception {
        log.info("Shutting down gRPC channel: {}", localNodeId);
        synchronized (channelLock) {
            closed = true;
        }

        // Deregister the JVM shutdown hook so it does not leak past close() (Luciferase-3l1b5). When close() is
        // itself running from the hook (JVM already shutting down), removeShutdownHook throws
        // IllegalStateException — ignore it, the hook is already executing.
        if (shutdownHookRegistered.compareAndSet(true, false)) {
            var hook = shutdownHook;
            shutdownHook = null;
            if (hook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException e) {
                    // JVM already in shutdown — hook is running and cannot be removed; safe to ignore.
                }
            }
        }

        // Shutdown all remote channels
        for (var entry : remoteChannels.entrySet()) {
            try {
                entry.getValue().shutdown().awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                entry.getValue().shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        remoteChannels.clear();

        // Shutdown server
        if (server != null) {
            server.shutdown();
            try {
                if (!server.awaitTermination(2, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Shutdown retry scheduler (Luciferase-0frcy.23)
        retryScheduler.shutdownNow();
        delayedSends.clear();    // after the scheduler stops, so that nothing new is held

        // Shutdown executor
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(2, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // A retry dropped with the scheduler, or an answer arriving after the executor stopped, reaches nobody
        pending.forEach(delivered -> delivered.complete(false));
        reportHeld();

        log.info("gRPC channel shutdown complete: {}", localNodeId);
    }

    /**
     * Get or create a gRPC channel to the target node (connection pooling). A send that passed the closed check before
     * {@link #close()} may arrive here after it: none is made then, as nothing would shut it down.
     *
     * @throws IllegalStateException if this channel is closed, or if plaintext has not been explicitly opted into and
     *                               TLS is not yet configured (see Luciferase-l9dny)
     */
    private ManagedChannel getOrCreateChannel(UUID targetNodeId) {
        synchronized (channelLock) {
            if (closed) {
                throw new IllegalStateException("Channel closed: no connection to node " + targetNodeId);
            }
            return remoteChannels.computeIfAbsent(targetNodeId, this::newChannel);
        }
    }

    private ManagedChannel newChannel(UUID nodeId) {
        var address = nodeAddresses.get(nodeId);
        if (address == null) {
            throw new IllegalStateException("No address registered for node: " + nodeId);
        }

        var parts = address.split(":");
        var host = parts[0];
        var port = Integer.parseInt(parts[1]);

        // mTLS takes precedence over the plaintext opt-in (Luciferase-l9dny / RDR-023): when outbound
        // channel credentials are configured, build a mutual-TLS channel; the server's
        // PeerAuthInterceptor then authenticates this client's certificate identity.
        var creds = this.channelCredentials;
        if (creds != null) {
            log.debug("Creating mTLS gRPC channel to {}:{}", host, port);
            TransportSecurity.requireChannelCredentials("GrpcBubbleNetworkChannel", creds);
            return TlsTransport.channelBuilder(host + ":" + port, creds, channelClock)
                .maxInboundMessageSize(com.hellblazer.luciferase.common.grpc.GrpcServerHardening
                                           .DEFAULT_MAX_INBOUND_MESSAGE_BYTES)
                .executor(executorService)
                .build();
        }

        // Client-side plaintext gate (Luciferase-7wzml.200). Passing this gate is an explicit
        // acknowledgement that plaintext is intentional, NOT a security guarantee — configure mTLS via
        // setCredentials(...) for authenticated transport (Luciferase-l9dny).
        if (!allowPlaintext) {
            throw new IllegalStateException(
                "transport requires either mTLS (setCredentials(...)) or an explicit plaintext "
                + "opt-in: call setAllowPlaintext(true) or use GrpcBubbleNetworkChannel(true). "
                + "Mutual TLS with peer verification (the peer is an active member; ids and ranks in requests "
                + "are not bound to it, Luciferase-ah3) is Luciferase-l9dny (RDR-023/RDR-005 cert plumbing).");
        }

        log.debug("Creating plaintext gRPC channel to {}:{} (opt-in)", host, port);
        return NettyChannelBuilder.forAddress(host, port)
            .usePlaintext()
            .executor(executorService)
            .build();
    }

    /**
     * Parse port from address string.
     */
    private int parsePort(String address) {
        var parts = address.split(":");
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid address format: " + address);
        }
        return Integer.parseInt(parts[1]);
    }

    // ==================== Proto Conversion Methods ====================

    private com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent convertToProto(EntityDepartureEvent event) {
        return com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent.newBuilder()
            .setVersion(1)
            .setEntityId(event.getEntityId().toString())
            .setSourceBubbleId(event.getSourceBubbleId().toString())
            .setTargetBubbleId(event.getTargetBubbleId().toString())
            .setState(convertToProtoState(event.getStateSnapshot()))
            .setTimestampNanos(event.getLamportClock())
            .build();
    }

    private com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck
            convertToProto(ViewSynchronyAck event) {
        return com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck.newBuilder()
            .setVersion(1)
            .setEntityId(event.getEntityId().toString())
            .setSourceBubbleId(event.getSourceBubbleId().toString())
            .setTargetBubbleId(event.getTargetBubbleId().toString())
            .setState(com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.OWNED)
            .setTimestampNanos(event.getLamportClock())
            .setSuccess(true)
            .setMemberCount(event.getStabilityTicksVerified())
            .build();
    }

    private com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent
            convertToProto(EntityRollbackEvent event) {
        return com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent.newBuilder()
            .setVersion(1)
            .setEntityId(event.getEntityId().toString())
            .setSourceBubbleId(event.getSourceBubbleId().toString())
            .setTargetBubbleId(event.getTargetBubbleId().toString())
            .setState(com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.ROLLBACK_OWNED)
            .setTimestampNanos(event.getLamportClock())
            .setRollbackReason(event.getReason())
            .setSourceInitiated(true)
            .build();
    }

    private EntityDepartureEvent convertFromProto(com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent proto, UUID sourceNodeId) {
        return new EntityDepartureEvent(
            UUID.fromString(proto.getEntityId()),
            sourceNodeId,
            UUID.fromString(proto.getTargetBubbleId()),
            convertFromProtoState(proto.getState()),
            proto.getTimestampNanos()
        );
    }

    private ViewSynchronyAck convertFromProto(
            com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck proto,
            UUID sourceNodeId) {
        return new ViewSynchronyAck(
            UUID.fromString(proto.getEntityId()),
            UUID.fromString(proto.getSourceBubbleId()),
            sourceNodeId,
            proto.getMemberCount(),
            proto.getTimestampNanos()
        );
    }

    private EntityRollbackEvent convertFromProto(
            com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent proto,
            UUID sourceNodeId) {
        return new EntityRollbackEvent(
            UUID.fromString(proto.getEntityId()),
            sourceNodeId,
            UUID.fromString(proto.getTargetBubbleId()),
            proto.getRollbackReason(),
            proto.getTimestampNanos()
        );
    }

    private com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState
            convertToProtoState(EntityMigrationState state) {
        return switch (state) {
            case OWNED -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.OWNED;
            case MIGRATING_OUT -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.MIGRATING_OUT;
            case DEPARTED -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.DEPARTED;
            case GHOST -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.GHOST;
            case MIGRATING_IN -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.MIGRATING_IN;
            case ROLLBACK_OWNED -> com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState.ROLLBACK_OWNED;
        };
    }

    private EntityMigrationState convertFromProtoState(
            com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityMigrationState state) {
        return switch (state) {
            case OWNED -> EntityMigrationState.OWNED;
            case MIGRATING_OUT -> EntityMigrationState.MIGRATING_OUT;
            case DEPARTED -> EntityMigrationState.DEPARTED;
            case GHOST -> EntityMigrationState.GHOST;
            case MIGRATING_IN -> EntityMigrationState.MIGRATING_IN;
            case ROLLBACK_OWNED -> EntityMigrationState.ROLLBACK_OWNED;
            default -> throw new IllegalArgumentException("Unknown state: " + state);
        };
    }

    // ==================== gRPC Service Implementation ====================

    /**
     * gRPC service implementation for BubbleMigrationService.
     * Handles incoming RPC calls and dispatches to listeners.
     */
    private class BubbleMigrationServiceImpl extends BubbleMigrationServiceGrpc.BubbleMigrationServiceImplBase {

        @Override
        public void initiateMigration(com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent request,
                                     StreamObserver<MigrationResponse> responseObserver) {
            try {
                // Extract source node ID from request
                var sourceNodeId = UUID.fromString(request.getSourceBubbleId());

                // A retry comes while the first call may still be in the listener, or after it: either way the listener
                // has had this departure, and the answer is the first call's
                forgetOldArrivals();
                var departure = request.getSourceBubbleId() + "|" + request.getEntityId() + "|"
                                + request.getTimestampNanos();
                var outcome = new CompletableFuture<Boolean>();
                var earlier = arrivals.putIfAbsent(departure, outcome);
                if (earlier != null) {
                    log.info("Departure of {} from {} repeated: answering from the first call", request.getEntityId(),
                             sourceNodeId);
                    earlier.thenAccept(taken -> answer(request, taken, responseObserver));
                    return;
                }

                // The answer follows the listener: the sender gives the entity up on a yes, so it is yes only once a
                // listener has taken it
                var listener = departureListener;
                executorService.execute(() -> {
                    var taken = false;
                    try {
                        if (listener != null) {
                            listener.onEntityDeparture(sourceNodeId, convertFromProto(request, sourceNodeId));
                            taken = true;
                        }
                    } catch (Exception e) {
                        refusalThrottled(sourceNodeId, UUID.fromString(request.getEntityId()), e);
                    } finally {
                        if (taken) {
                            synchronized (takenArrivals) {
                                takenArrivals.add(new Taken(departure, clock.nanoTime() + REDELIVERY_WINDOW_NS));
                            }
                        } else {
                            arrivals.remove(departure, outcome); // the next one may be taken
                        }
                        outcome.complete(taken);
                        answer(request, taken, responseObserver);
                    }
                });

            } catch (Exception e) {
                log.error("Error handling initiateMigration", e);
                responseObserver.onError(Status.INTERNAL
                    .withDescription("Error processing migration: " + e.getMessage())
                    .asRuntimeException());
            }
        }

        private void answer(com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent request,
                            boolean taken, StreamObserver<MigrationResponse> responseObserver) {
            try {
                responseObserver.onNext(MigrationResponse.newBuilder()
                                                         .setVersion(1)
                                                         .setEntityId(request.getEntityId())
                                                         .setSourceBubbleId(request.getSourceBubbleId())
                                                         .setTargetBubbleId(request.getTargetBubbleId())
                                                         .setAccepted(taken)
                                                         .setResponseTimestamp(clock.currentTimeMillis())
                                                         .build());
                responseObserver.onCompleted();
            } catch (RuntimeException e) {
                // The caller stopped waiting
                log.debug("No answer sent for {}: {}", request.getEntityId(), e.toString());
            }
        }

        @Override
        public void acknowledgeViewSynchrony(
                com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck request,
                StreamObserver<com.hellblazer.luciferase.lucien.distributed.migration.proto.ViewSynchronyAck> responseObserver) {
            try {
                // The ack originates from the target bubble, which writes its own identity
                // into sourceBubbleId (see convertToProto). Read sourceBubbleId — reading
                // targetBubbleId yielded a phantom id and orphaned the source FSM
                // (Luciferase-wikxz).
                var sourceNodeId = UUID.fromString(request.getSourceBubbleId());

                // Dispatch to listener asynchronously
                if (ackListener != null) {
                    executorService.execute(() -> {
                        try {
                            var ack = convertFromProto(request, sourceNodeId);
                            ackListener.onViewSynchronyAck(sourceNodeId, ack);
                        } catch (Exception e) {
                            log.error("Error dispatching ViewSynchronyAck", e);
                        }
                    });
                }

                // Echo back the ack
                responseObserver.onNext(request);
                responseObserver.onCompleted();

            } catch (Exception e) {
                log.error("Error handling acknowledgeViewSynchrony", e);
                responseObserver.onError(Status.INTERNAL
                    .withDescription("Error processing ack: " + e.getMessage())
                    .asRuntimeException());
            }
        }

        @Override
        public void rollbackMigration(
                com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent request,
                StreamObserver<com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityRollbackEvent> responseObserver) {
            try {
                // Extract source node ID from request
                var sourceNodeId = UUID.fromString(request.getSourceBubbleId());

                // Dispatch to listener asynchronously
                if (rollbackListener != null) {
                    executorService.execute(() -> {
                        try {
                            var rollback = convertFromProto(request, sourceNodeId);
                            rollbackListener.onEntityRollback(sourceNodeId, rollback);
                        } catch (Exception e) {
                            log.error("Error dispatching EntityRollbackEvent", e);
                        }
                    });
                }

                // Echo back the rollback
                responseObserver.onNext(request);
                responseObserver.onCompleted();

            } catch (Exception e) {
                log.error("Error handling rollbackMigration", e);
                responseObserver.onError(Status.INTERNAL
                    .withDescription("Error processing rollback: " + e.getMessage())
                    .asRuntimeException());
            }
        }

        @Override
        public void healthCheck(HealthCheckRequest request,
                               StreamObserver<HealthCheckResponse> responseObserver) {
            var response = HealthCheckResponse.newBuilder()
                .setVersion(1)
                .setBubbleId(localNodeId.toString())
                .setHealthy(true)
                .setResponseTimestamp(clock.currentTimeMillis())
                .setStatusMessage("OK")
                .setPendingMigrations(0)
                .setActiveEntities(0)
                .build();

            responseObserver.onNext(response);
            responseObserver.onCompleted();
        }
    }
}
