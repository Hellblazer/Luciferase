/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.GrpcServerHardening;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.distributed.RankBounds;
import com.hellblazer.luciferase.lucien.distributed.SerialMessages;
import com.hellblazer.luciferase.lucien.distributed.TlsTransport;
import com.hellblazer.luciferase.lucien.distributed.TransportSecurity;
import com.hellblazer.luciferase.lucien.balancing.proto.*;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Map;

/**
 * Implementation of the BalanceCoordinator gRPC service using virtual threads.
 *
 * This service handles distributed tree balancing coordination between processes
 * in a spatial index system. It uses virtual threads for scalable concurrent
 * processing and synchronous call patterns for simplified logic.
 *
 * <p><b>Hardening contract</b> (RDR-013, RDR-005, Luciferase-06ujn, Luciferase-va5): this class is the
 * {@code BindableService} impl. {@link #buildServer} is the wire-facing host: it takes a
 * {@code GrpcCredentialFactory.ServerAuth} (mTLS credentials plus the {@code PeerAuthInterceptor} that verifies the
 * peer) and applies the explicit inbound size bound, exactly as {@code GhostCommunicationManager} does. There is no
 * default: plaintext needs {@code ServerAuth.insecure()}, which logs a warning. Tests may still bind the service
 * to an {@code InProcessServerBuilder} directly. Every rank a request carries is range-checked and rejected with
 * {@code INVALID_ARGUMENT} when out of range, before the request is counted or reaches the provider: the
 * {@code requester_rank} or {@code initiator_rank} of each unary request, the {@code responder_rank} of a violation
 * batch, the {@code source_rank} of each violation in it, and the {@code refinements_per_rank} keys of a balance
 * update on the stream (which ends the stream). A rank is not bound to the authenticated member; see
 * {@link RankBounds}. A rejected request is counted in {@code rejectedCount}, not in {@code requestCount} or
 * {@code coordinationCount}.
 * A refinement response is capped at {@code MAX_RESPONSE_ELEMENTS} ghost elements: the provider is told the cap
 * ({@link BalanceProvider#getGhostElementsForRefinement(RefinementRequest, int)}) and a provider that stops building at
 * the cap plus one never holds more; a provider that does not override that method builds its whole list first, and
 * the server then refuses an over-cap answer.
 * Each stream's messages run one at a time, in order, with gRPC flow control ({@link SerialMessages}).
 *
 * @author Hal Hildebrand
 */
public class BalanceCoordinatorServer extends BalanceCoordinatorGrpc.BalanceCoordinatorImplBase {

    private static final Logger log = LoggerFactory.getLogger(BalanceCoordinatorServer.class);

    // Luciferase-06ujn: a refinement request may name boundary keys; cap the count (the inbound message bound caps
    // only the bytes). Rejected with INVALID_ARGUMENT before the request is counted or reaches the provider.
    static final int MAX_BOUNDARY_KEYS = 65_536;

    // Luciferase-06ujn: a violation batch is a repeated field; the 4 MiB inbound bound alone admits hundreds of
    // thousands of tiny violations, each of which processViolations walks. Same cap as the boundary keys.
    static final int MAX_VIOLATIONS = 65_536;

    // Luciferase-06ujn: the most ghost elements one refinement response may carry. The inbound bound caps the
    // request; the response is built from the provider's list, so it is capped here (same bound as the ghost service).
    static final int MAX_RESPONSE_ELEMENTS = 1_000_000;

    // Luciferase-06ujn: largest rank a request may claim; see RankBounds.
    private final int maxRank;

    // Largest number of ghost elements one refinement response may carry (MAX_RESPONSE_ELEMENTS unless lowered for a test)
    private final int maxResponseElements;

    // Balance provider for accessing balance state
    private final BalanceProvider balanceProvider;

    // Injected clock for deterministic time (testable)
    private volatile Clock clock = Clock.system();

    // Virtual thread executor for concurrent operations
    private final ExecutorService virtualExecutor;

    // Statistics tracking
    private final AtomicLong requestCount;
    private final AtomicLong coordinationCount;
    private final AtomicLong rejectedCount;
    private final AtomicLong streamUpdateCount;

    // RDR-013 / Luciferase-7wzml.6: cap concurrent streaming sessions. Many cheap streams would otherwise pin
    // unbounded virtual-thread tasks + activeStreams entries (connection-level DoS). Mirror GhostExchangeServiceImpl.
    private static final int MAX_ACTIVE_STREAMS = 1024;

    // Active streaming sessions
    private final Map<String, StreamSession> activeStreams;

    // Atomic counter for exact cap enforcement — gates before map.put() so size-check and admission are atomic.
    private final AtomicInteger activeStreamCount = new AtomicInteger(0);

    /**
     * Creates a new balance coordinator service implementation.
     *
     * @param balanceProvider provider for accessing balance state
     */
    public BalanceCoordinatorServer(BalanceProvider balanceProvider) {
        this(balanceProvider, RankBounds.DEFAULT_MAX_RANK);
    }

    /**
     * Creates a new balance coordinator service implementation with an explicit rank bound.
     *
     * @param balanceProvider provider for accessing balance state
     * @param maxRank largest rank a request may claim; a request outside {@code [0, maxRank]} is rejected with
     *        {@code INVALID_ARGUMENT} (Luciferase-06ujn)
     */
    public BalanceCoordinatorServer(BalanceProvider balanceProvider, int maxRank) {
        this(balanceProvider, maxRank, MAX_RESPONSE_ELEMENTS);
    }

    BalanceCoordinatorServer(BalanceProvider balanceProvider, int maxRank, int maxResponseElements) {
        this.maxRank = RankBounds.requireValidMaxRank(maxRank);
        this.maxResponseElements = maxResponseElements;
        this.balanceProvider = balanceProvider;
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.requestCount = new AtomicLong(0);
        this.coordinationCount = new AtomicLong(0);
        this.rejectedCount = new AtomicLong(0);
        this.streamUpdateCount = new AtomicLong(0);
        this.activeStreams = new ConcurrentHashMap<>();

        log.info("BalanceCoordinatorServer initialized for rank {}", balanceProvider.getCurrentRank());
    }

    /**
     * Builds the wire-facing gRPC server for this service: the {@code ServerAuth} credentials, its peer-verifying
     * interceptor, and an explicit inbound message bound. The caller starts and stops the returned server.
     *
     * @param port the port to bind; 0 picks a free port
     * @param serverAuth credentials and interceptor from {@code GrpcCredentialFactory.serverAuth(...)}, or
     *        {@code ServerAuth.insecure()} for tests and loopback development, which logs a warning; null is refused
     * @param maxInboundMessageBytes explicit inbound message bound, positive
     */
    public Server buildServer(int port, GrpcCredentialFactory.ServerAuth serverAuth, int maxInboundMessageBytes) {
        TransportSecurity.requireServerAuth("BalanceCoordinatorServer", serverAuth);
        var builder = TlsTransport.serverBuilder(port, serverAuth.credentials()).addService(this);
        if (serverAuth.interceptor() != null) {
            builder.intercept(serverAuth.interceptor());
        }
        GrpcServerHardening.applyInboundLimit(builder, maxInboundMessageBytes);
        return builder.build();
    }

    /**
     * Rejects the call and returns true when {@code rank} is outside {@code [0, maxRank]}.
     */
    private boolean rejectRank(String field, int rank, StreamObserver<?> responseObserver) {
        if (RankBounds.inRange(rank, maxRank)) {
            return false;
        }
        rejectedCount.incrementAndGet();
        log.warn("Rejecting balance request: {} {} not in [0, {}]", field, rank, maxRank);
        responseObserver.onError(RankBounds.invalid(field, rank, maxRank));
        return true;
    }

    /**
     * Injects a clock for deterministic testing. Uses {@link Clock#system()} by default.
     *
     * @param clock the clock to use
     */
    public void setClock(Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    /**
     * Handles refinement requests from remote processes.
     *
     * @param request the refinement request
     * @param responseObserver observer for sending the response
     */
    @Override
    public void requestRefinement(RefinementRequest request, StreamObserver<RefinementResponse> responseObserver) {
        // validated before the request is counted or handed to the provider; a rejected request is counted in
        // rejectedCount, not in requestCount
        if (rejectRank("requester_rank", request.getRequesterRank(), responseObserver)) {
            return;
        }
        if (request.getBoundaryKeysCount() > MAX_BOUNDARY_KEYS) {
            rejectedCount.incrementAndGet();
            log.warn("Rejecting refinement request from rank {}: {} boundary keys exceeds cap {}",
                     request.getRequesterRank(), request.getBoundaryKeysCount(), MAX_BOUNDARY_KEYS);
            responseObserver.onError(Status.INVALID_ARGUMENT
                                         .withDescription("too many boundary_keys in refinement request: "
                                                          + request.getBoundaryKeysCount() + " > " + MAX_BOUNDARY_KEYS)
                                         .asRuntimeException());
            return;
        }
        requestCount.incrementAndGet();

        // Use virtual thread for processing to avoid blocking the gRPC thread pool
        virtualExecutor.submit(() -> {
            try {
                log.debug("Processing refinement request from rank {} for tree {} at level {}",
                         request.getRequesterRank(), request.getRequesterTreeId(), request.getTreeLevel());

                // Record the request
                balanceProvider.recordRefinementRequest(request);

                // Get ghost elements for refinement
                // the provider is told the cap, so one that honors it stops building at cap + 1
                var ghostElements = balanceProvider.getGhostElementsForRefinement(request, maxResponseElements);
                if (ghostElements.size() > maxResponseElements) {
                    log.warn("Rejecting refinement request from rank {}: {} ghost elements exceeds cap {}",
                             request.getRequesterRank(), ghostElements.size(), maxResponseElements);
                    responseObserver.onError(Status.RESOURCE_EXHAUSTED
                                                 .withDescription("refinement response would exceed element cap: "
                                                                  + ghostElements.size() + " > " + maxResponseElements)
                                                 .asRuntimeException());
                    return;
                }

                // Build response
                var responseBuilder = RefinementResponse.newBuilder()
                    .setResponderRank(balanceProvider.getCurrentRank())
                    .setResponderTreeId(request.getRequesterTreeId())
                    .setRoundNumber(request.getRoundNumber())
                    .setTimestamp(clock.currentTimeMillis())
                    // an answer over the cap has been refused above, so no element is cut from this one
                    .setComplete(balanceProvider.answersEveryAskedCell(request));

                // Add ghost elements
                for (var element : ghostElements) {
                    responseBuilder.addGhostElements(element);
                }

                // Determine if further refinement is needed
                var needsFurtherRefinement = !ghostElements.isEmpty() &&
                    ghostElements.stream().anyMatch(GhostElement::getNeedsRefinement);
                responseBuilder.setNeedsFurtherRefinement(needsFurtherRefinement);

                var response = responseBuilder.build();
                responseObserver.onNext(response);
                responseObserver.onCompleted();

                log.debug("Sent {} ghost elements to rank {} for refinement",
                         ghostElements.size(), request.getRequesterRank());

                // Record applied refinements
                if (!ghostElements.isEmpty()) {
                    balanceProvider.recordRefinementApplied(request.getRequesterRank(), ghostElements.size());
                }

            } catch (Exception e) {
                log.error("Error processing refinement request from rank {}: {}",
                         request.getRequesterRank(), e.getMessage(), e);
                responseObserver.onError(e);
            }
        });
    }

    /**
     * Handles balance coordination requests.
     *
     * @param request the coordination request
     * @param responseObserver observer for sending the response
     */
    @Override
    public void coordinateBalance(BalanceCoordinationRequest request,
                                  StreamObserver<BalanceCoordinationResponse> responseObserver) {
        if (rejectRank("initiator_rank", request.getInitiatorRank(), responseObserver)) {
            return;
        }
        coordinationCount.incrementAndGet();

        virtualExecutor.submit(() -> {
            try {
                log.debug("Processing balance coordination from rank {} for tree {}",
                         request.getInitiatorRank(), request.getInitiatorTreeId());

                var responseBuilder = BalanceCoordinationResponse.newBuilder();

                // Check if coordination is accepted
                var accepted = balanceProvider.acceptCoordination(request);
                responseBuilder.setCoordinationAccepted(accepted);

                if (accepted) {
                    // Assign round for this participant
                    var assignedRound = balanceProvider.assignRound(request);
                    responseBuilder.setAssignedRound(assignedRound);
                    responseBuilder.setErrorMessage("");

                    log.debug("Accepted balance coordination from rank {}, assigned round {}",
                             request.getInitiatorRank(), assignedRound);
                } else {
                    responseBuilder.setAssignedRound(-1);
                    responseBuilder.setErrorMessage("Coordination rejected by rank " +
                                                   balanceProvider.getCurrentRank());

                    log.warn("Rejected balance coordination from rank {}",
                            request.getInitiatorRank());
                }

                responseObserver.onNext(responseBuilder.build());
                responseObserver.onCompleted();

            } catch (Exception e) {
                log.error("Error processing coordination request from rank {}: {}",
                         request.getInitiatorRank(), e.getMessage(), e);
                responseObserver.onError(e);
            }
        });
    }

    /**
     * Handles streaming balance updates for real-time monitoring.
     *
     * <p>The concurrent-session cap is enforced atomically via {@link #activeStreamCount}:
     * the counter is incremented <em>before</em> the map put, so no two racing callers can
     * both observe {@code count < cap} and both be admitted (TOCTOU-free).
     * On rejection the counter is decremented immediately before returning. On stream close
     * (either {@code onCompleted} or {@code onError}) the counter is decremented exactly once
     * via the session's own decrement-and-remove helper to guard against double-decrement.
     *
     * @param responseObserver observer for sending statistics
     * @return observer for receiving statistics
     */
    @Override
    public StreamObserver<BalanceStatistics> streamBalanceUpdates(
            StreamObserver<BalanceStatistics> responseObserver) {

        // RDR-013 / Luciferase-7wzml.6: atomic cap — increment FIRST, then check.
        // If over cap, decrement and reject without touching the map (no leak-before-put).
        int count = activeStreamCount.incrementAndGet();
        if (count > MAX_ACTIVE_STREAMS) {
            activeStreamCount.decrementAndGet();
            log.warn("Rejecting balance stream: {} active streams at cap {}", count - 1, MAX_ACTIVE_STREAMS);
            responseObserver.onError(Status.RESOURCE_EXHAUSTED
                                         .withDescription("too many concurrent balance streams")
                                         .asRuntimeException());
            return new StreamObserver<BalanceStatistics>() {
                @Override public void onNext(BalanceStatistics s) { }
                @Override public void onError(Throwable t) { }
                @Override public void onCompleted() { }
            };
        }

        var sessionId = "stream-" + streamUpdateCount.incrementAndGet();
        var session = new StreamSession(sessionId, responseObserver);
        activeStreams.put(sessionId, session);

        log.debug("Started balance update streaming session: {}", sessionId);

        // one message at a time and in order, with gRPC flow control (Luciferase-06ujn); built here because it turns
        // auto-request off
        var messages = new SerialMessages<BalanceStatistics>(responseObserver, virtualExecutor,
                                                             stats -> processStreamUpdate(session, stats),
                                                             () -> releaseStream(sessionId));
        return new StreamObserver<BalanceStatistics>() {
            @Override
            public void onNext(BalanceStatistics stats) {
                messages.offer(stats);
            }

            @Override
            public void onError(Throwable t) {
                log.error("Streaming error in session {}: {}", sessionId, t.getMessage(), t);
                if (activeStreams.remove(sessionId) != null) {
                    activeStreamCount.decrementAndGet();
                }
            }

            @Override
            public void onCompleted() {
                log.debug("Streaming session completed: {}", sessionId);
                if (activeStreams.remove(sessionId) != null) {
                    activeStreamCount.decrementAndGet();
                }
                responseObserver.onCompleted();
            }
        };
    }

    /**
     * Exchanges 2:1 balance violations during butterfly pattern rounds.
     * Implements bidirectional exchange: receives violations from requester,
     * processes them, and returns this partition's current violation set.
     *
     * @param request the violation batch from remote partition
     * @param responseObserver observer for sending the response batch
     */
    @Override
    public void exchangeViolations(ViolationBatch request, StreamObserver<ViolationBatch> responseObserver) {
        if (rejectRank("requester_rank", request.getRequesterRank(), responseObserver)) {
            return;
        }
        if (request.getViolationsCount() > MAX_VIOLATIONS) {
            rejectedCount.incrementAndGet();
            log.warn("Rejecting violation exchange from rank {}: {} violations exceeds cap {}",
                     request.getRequesterRank(), request.getViolationsCount(), MAX_VIOLATIONS);
            responseObserver.onError(Status.INVALID_ARGUMENT
                                         .withDescription("too many violations in batch: "
                                                          + request.getViolationsCount() + " > " + MAX_VIOLATIONS)
                                         .asRuntimeException());
            return;
        }
        // Luciferase-06ujn: the batch names the responder, and each violation names the rank it came from. The count
        // is capped above, so this loop is bounded.
        if (rejectRank("responder_rank", request.getResponderRank(), responseObserver)) {
            return;
        }
        if (request.getMissingRanksCount() > MAX_VIOLATIONS) {
            rejectedCount.incrementAndGet();
            log.warn("Rejecting violation exchange from rank {}: {} missing ranks exceeds cap {}",
                     request.getRequesterRank(), request.getMissingRanksCount(), MAX_VIOLATIONS);
            responseObserver.onError(Status.INVALID_ARGUMENT
                                         .withDescription("too many missing ranks in batch: "
                                                          + request.getMissingRanksCount() + " > " + MAX_VIOLATIONS)
                                         .asRuntimeException());
            return;
        }
        for (int i = 0; i < request.getMissingRanksCount(); i++) {
            if (rejectRank("missing_ranks[" + i + "]", request.getMissingRanks(i), responseObserver)) {
                return;
            }
        }
        for (int i = 0; i < request.getViolationsCount(); i++) {
            if (rejectRank("violations[" + i + "].source_rank", request.getViolations(i).getSourceRank(),
                           responseObserver)) {
                return;
            }
        }
        virtualExecutor.submit(() -> {
            try {
                log.debug("Processing violation exchange from rank {} in round {}: {} violations",
                         request.getRequesterRank(), request.getRoundNumber(),
                         request.getViolationsCount());

                // Process received violations and get response batch
                var responseBatch = balanceProvider.processViolations(request);

                responseObserver.onNext(responseBatch);
                responseObserver.onCompleted();

                log.debug("Exchanged {} violations with rank {} in round {}: sent {} back",
                         request.getViolationsCount(), request.getRequesterRank(),
                         request.getRoundNumber(), responseBatch.getViolationsCount());

            } catch (Exception e) {
                log.error("Error processing violation exchange from rank {}: {}",
                         request.getRequesterRank(), e.getMessage(), e);
                responseObserver.onError(e);
            }
        });
    }

    /**
     * Provides balance statistics for monitoring and debugging.
     *
     * @param request the statistics request
     * @param responseObserver observer for sending the response
     */
    @Override
    public void getBalanceStatistics(BalanceCoordinationRequest request,
                                    StreamObserver<BalanceStatistics> responseObserver) {
        if (rejectRank("initiator_rank", request.getInitiatorRank(), responseObserver)) {
            return;
        }
        virtualExecutor.submit(() -> {
            try {
                var stats = balanceProvider.getStatistics();
                responseObserver.onNext(stats);
                responseObserver.onCompleted();

            } catch (Exception e) {
                log.error("Error getting balance stats for rank {}: {}",
                         request.getInitiatorRank(), e.getMessage(), e);
                responseObserver.onError(e);
            }
        });
    }

    /** Releases a stream's session; true when this call did, so the stream was still active. */
    private boolean releaseStream(String sessionId) {
        if (activeStreams.remove(sessionId) != null) {
            activeStreamCount.decrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Processes a streaming balance update.
     */
    private void processStreamUpdate(StreamSession session, BalanceStatistics stats) {
        try {
            // Luciferase-06ujn: the keys of refinements_per_rank are ranks. Range-check them before any provider
            // call; an out-of-range key ends the stream with INVALID_ARGUMENT.
            for (var rank : stats.getRefinementsPerRankMap().keySet()) {
                if (!RankBounds.inRange(rank, maxRank)) {
                    log.warn("Rejecting balance stream {}: refinements_per_rank key {} not in [0, {}]",
                             session.sessionId, rank, maxRank);
                    // remove BEFORE onError (shutdown() must not complete an errored observer); only one of several
                    // concurrent tasks terminates the stream
                    if (activeStreams.remove(session.sessionId) != null) {
                        activeStreamCount.decrementAndGet();
                        rejectedCount.incrementAndGet();
                        session.responseObserver.onError(RankBounds.invalid("refinements_per_rank key", rank, maxRank));
                    }
                    return;
                }
            }
            log.debug("Received balance update in session {}: {} rounds completed",
                     session.sessionId, stats.getTotalRoundsCompleted());

            // Echo back current local statistics
            var localStats = balanceProvider.getStatistics();
            session.responseObserver.onNext(localStats);

        } catch (Exception e) {
            log.error("Error processing stream update in session {}: {}",
                     session.sessionId, e.getMessage(), e);
        }
    }

    /**
     * Gets service statistics for monitoring.
     *
     * @return map of statistics
     */
    public Map<String, Object> getServiceStats() {
        return Map.of(
            "rank", balanceProvider.getCurrentRank(),
            "requestCount", requestCount.get(),
            "coordinationCount", coordinationCount.get(),
            "rejectedCount", rejectedCount.get(),
            "streamUpdateCount", streamUpdateCount.get(),
            "activeStreams", activeStreams.size()
        );
    }

    /**
     * Shuts down the service and cleans up resources.
     */
    public void shutdown() {
        log.info("Shutting down BalanceCoordinatorServer");

        // Close all active streams; decrement counter for each removed session.
        activeStreams.values().forEach(session -> {
            try {
                session.responseObserver.onCompleted();
            } catch (Exception e) {
                log.warn("Error closing stream session {}: {}", session.sessionId, e.getMessage());
            }
        });
        activeStreams.clear();
        // Reset to 0 rather than addAndGet(-cleared): a stream admitted concurrently between the
        // forEach above and this clear() would be erased by clear() without a paired decrement
        // (its onCompleted/onError finds remove()==null and skips), leaving the counter negative.
        // After shutdown the map is empty, so the count is definitively 0.
        activeStreamCount.set(0);

        // Shutdown virtual thread executor
        virtualExecutor.shutdown();
    }

    /**
     * Represents an active streaming session.
     */
    private static class StreamSession {
        final String sessionId;
        final StreamObserver<BalanceStatistics> responseObserver;

        StreamSession(String sessionId, StreamObserver<BalanceStatistics> responseObserver) {
            this.sessionId = sessionId;
            this.responseObserver = responseObserver;
        }
    }

    /**
     * Interface for providing access to balance state and related operations.
     * <p>
     * A provider's answer to a refinement request has to hold what the requester takes it to hold: every ghost this
     * partition now has in the cells asked about, under the rank and tree ID it publishes them with. A requester that is
     * pushed its ghosts retires, of those of this rank it held in the cells, or below one: on any answer, one in a cell
     * that strictly contains a cell where the answer places the same entity, unless the answer also lists it in its own
     * cell (an entity that spans both); on a complete answer, also every other one the answer does not list in its
     * cell. An answer is complete when {@link #answersEveryAskedCell} is true. The
     * contract is stated at
     * {@link com.hellblazer.luciferase.lucien.balancing.RefinementExchange#requestRefinementAsync} and in
     * {@link com.hellblazer.luciferase.lucien.balancing.CrossPartitionBalancePhase}; {@link ForestBalanceProvider}
     * honours it from a partition's forest.
     */
    public interface BalanceProvider {

        /**
         * Gets the current process rank.
         *
         * @return the process rank
         */
        int getCurrentRank();

        /**
         * Gets ghost elements for a refinement request.
         *
         * @param request the refinement request
         * @return list of ghost elements to send
         */
        List<GhostElement> getGhostElementsForRefinement(RefinementRequest request);

        /**
         * Gets ghost elements for a refinement request, told how many the server will send at most. A provider that
         * can stop early returns no more than {@code maxElements + 1} elements: the extra one is how the server sees
         * that the answer is over the cap, which it then refuses. The default calls
         * {@link #getGhostElementsForRefinement(RefinementRequest)}, so it builds the whole list before it is cut to
         * {@code maxElements + 1}; the server's memory is bounded by the provider, not by this default.
         *
         * @param request     the refinement request
         * @param maxElements the most elements the server sends in one response
         * @return list of ghost elements to send, at most {@code maxElements + 1} long
         */
        default List<GhostElement> getGhostElementsForRefinement(RefinementRequest request, int maxElements) {
            var all = getGhostElementsForRefinement(request);
            return all.size() > maxElements + 1L ? all.subList(0, maxElements + 1) : all;
        }

        /**
         * Whether the elements given for {@code request} are everything this partition holds in every cell it names. The
         * requester then retires the ghosts of this rank it holds there that are not among them, so a provider that can
         * leave one out, for any reason but failing the request, says false. The default is false: the requester then
         * retires only the ghosts that a finer element of the same entity supersedes, and, where its ghosts are pushed,
         * the ghost of an entity that has left a cell or this partition stays, with whatever violation stands against
         * it. The requester's balance result names such a ghost only if its requests asked about the ghost's cell in
         * enough rounds (see {@code BalanceResult#unconfirmedGhosts}), so it may name none.
         *
         * @param request the refinement request
         * @return true if the answer is everything held in the asked cells
         */
        default boolean answersEveryAskedCell(RefinementRequest request) {
            return false;
        }

        /**
         * Determines if a coordination request should be accepted.
         *
         * @param request the coordination request
         * @return true if accepted, false otherwise
         */
        boolean acceptCoordination(BalanceCoordinationRequest request);

        /**
         * Assigns a round number for a coordination request.
         *
         * @param request the coordination request
         * @return the assigned round number
         */
        int assignRound(BalanceCoordinationRequest request);

        /**
         * Gets current balance statistics.
         *
         * @return balance statistics
         */
        BalanceStatistics getStatistics();

        /**
         * Records a refinement request.
         *
         * @param request the refinement request
         */
        void recordRefinementRequest(RefinementRequest request);

        /**
         * Records applied refinements.
         *
         * @param rank the rank that applied refinements
         * @param count the number of refinements applied
         */
        void recordRefinementApplied(int rank, int count);

        /**
         * Processes received violation batch during butterfly pattern exchange.
         * Implements bidirectional exchange by returning this partition's current violations. The batch returned has to
         * carry the ranks this partition knows its violations are short of ({@code missing_ranks}), and an
         * implementation that keeps the requester's violations has to keep the requester's missing ranks with them:
         * without that, a rank two exchanges away reads a partial result as a complete one.
         *
         * @param batch the violation batch from remote partition
         * @return violation batch containing this partition's current violations
         */
        ViolationBatch processViolations(ViolationBatch batch);
    }
}
