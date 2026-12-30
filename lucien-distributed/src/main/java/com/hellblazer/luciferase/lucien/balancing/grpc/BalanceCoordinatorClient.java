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

import com.hellblazer.luciferase.lucien.balancing.BalanceConfiguration;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.lucien.distributed.RankBounds;
import com.hellblazer.luciferase.lucien.distributed.TlsTransport;
import com.hellblazer.luciferase.lucien.distributed.TransportSecurity;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.balancing.proto.*;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SpatialKey;
import io.grpc.ChannelCredentials;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Client for communicating with remote BalanceCoordinator services using virtual threads.
 *
 * This client provides synchronous and asynchronous methods for requesting refinements,
 * coordinating balance operations, and monitoring balance statistics with remote processes.
 * It uses connection pooling, request batching, and virtual threads for scalability.
 *
 * @author Hal Hildebrand
 */
public class BalanceCoordinatorClient {

    private static final Logger log = LoggerFactory.getLogger(BalanceCoordinatorClient.class);

    // Connection management
    private final Map<Integer, ManagedChannel> channels;
    private final Map<Integer, BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub> blockingStubs;
    private final Map<Integer, BalanceCoordinatorGrpc.BalanceCoordinatorStub> asyncStubs;

    // Configuration
    private final int currentRank;
    private final ServiceDiscovery serviceDiscovery;
    private final int batchSize;
    private final long batchTimeoutMillis;
    private final ChannelCredentials channelCredentials;
    private final int maxRank;

    // Virtual thread executor for concurrent operations
    private final ExecutorService virtualExecutor;

    // Statistics
    private final AtomicLong requestCount;
    private final AtomicLong coordinationCount;
    private final AtomicLong streamCount;
    private final AtomicLong failureCount;
    private final AtomicLong batchedRequestCount;

    // Active streaming connections
    private final Map<String, StreamingConnection> activeStreams;

    // Request batching
    private final Map<Integer, BatchQueue> batchQueues;

    // The deadline of each call to a remote process
    private volatile Duration callTimeout = BalanceConfiguration.DEFAULT_TIMEOUT_PER_ROUND;

    // Clock for deterministic timestamps (injectable for testing)
    private volatile Clock clock = Clock.system();
    // what a channel is built with, so that setClock reaches the channels already cached
    private final Clock channelClock = new DelegatingClock(() -> clock);

    // Shared scheduler for all BatchQueues (avoids per-queue thread leak)
    private final ScheduledExecutorService batchScheduler;

    /**
     * Creates a new balance coordinator client with explicit outbound channel credentials (RDR-005).
     *
     * @param currentRank the rank of this process
     * @param serviceDiscovery service discovery mechanism
     * @param batchSize maximum batch size
     * @param batchTimeoutMillis maximum time to wait before sending partial batch
     * @param channelCredentials transport credentials for outbound channels —
     *        {@code GrpcCredentialFactory.mtlsChannel(...)} for mTLS, or
     *        {@code GrpcCredentialFactory.insecureChannel()} to opt out for tests and loopback development
     *        (logged at WARN); {@code null} is refused
     */
    public BalanceCoordinatorClient(int currentRank, ServiceDiscovery serviceDiscovery,
                                   int batchSize, long batchTimeoutMillis,
                                   ChannelCredentials channelCredentials) {
        this(currentRank, serviceDiscovery, batchSize, batchTimeoutMillis, channelCredentials,
             RankBounds.DEFAULT_MAX_RANK);
    }

    /**
     * Creates a new balance coordinator client that rejects a response carrying a rank above {@code maxRank}.
     *
     * @param maxRank largest rank a response may carry (a {@code requester_rank}, {@code responder_rank},
     *        {@code owner_rank}, {@code source_rank}, or a key of {@code refinements_per_rank}); a response with a
     *        rank outside {@code [0, maxRank]} is rejected whole, before any element of it is converted or returned
     * @see #BalanceCoordinatorClient(int, ServiceDiscovery, int, long, ChannelCredentials)
     */
    public BalanceCoordinatorClient(int currentRank, ServiceDiscovery serviceDiscovery,
                                   int batchSize, long batchTimeoutMillis,
                                   ChannelCredentials channelCredentials, int maxRank) {
        this.maxRank = RankBounds.requireValidMaxRank(maxRank);
        this.currentRank = currentRank;
        this.serviceDiscovery = serviceDiscovery;
        this.batchSize = batchSize;
        this.batchTimeoutMillis = batchTimeoutMillis;
        this.channelCredentials = TransportSecurity.requireChannelCredentials(
            "BalanceCoordinatorClient rank " + currentRank, channelCredentials);
        this.channels = new ConcurrentHashMap<>();
        this.blockingStubs = new ConcurrentHashMap<>();
        this.asyncStubs = new ConcurrentHashMap<>();
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.requestCount = new AtomicLong(0);
        this.coordinationCount = new AtomicLong(0);
        this.streamCount = new AtomicLong(0);
        this.failureCount = new AtomicLong(0);
        this.batchedRequestCount = new AtomicLong(0);
        this.activeStreams = new ConcurrentHashMap<>();
        this.batchQueues = new ConcurrentHashMap<>();
        this.batchScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "balance-batch-scheduler-" + currentRank);
            t.setDaemon(true);
            return t;
        });

        log.info("BalanceCoordinatorClient initialized for rank {} with batch size {}, timeout {}ms",
                currentRank, batchSize, batchTimeoutMillis);
    }

    /**
     * Injects the clock of the request timestamps and of the channels' re-verification of a server, for the channels
     * already built too.
     *
     * @param clock the clock to use; {@code Clock.system()} by default
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
    }

    /**
     * Sets the deadline of each call to a remote process, the streaming one apart. A balance passes its
     * {@link BalanceConfiguration#timeoutPerRound()} here, through {@link GrpcBalanceExchange#setRequestTimeout}; the
     * default is that configuration's default.
     *
     * @param timeout the deadline, positive
     */
    public void setCallTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        this.callTimeout = timeout;
    }

    /** The stub of a single call, with its deadline. */
    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub bounded(
            BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub stub) {
        return stub.withDeadlineAfter(TimeUnit.NANOSECONDS.convert(callTimeout), TimeUnit.NANOSECONDS);
    }

    /**
     * Requests refinement from a remote process synchronously.
     *
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to request refinement for
     * @param roundNumber the balance round number
     * @param treeLevel the tree level requiring refinement
     * @param boundaryKeys specific boundary keys to refine (optional)
     * @return the refinement response, or null if request fails
     */
    public RefinementResponse requestRefinement(int targetRank, long treeId, int roundNumber,
                                               int treeLevel, List<SpatialKey> boundaryKeys) {
        requestCount.incrementAndGet();

        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                log.warn("No connection available to rank {}", targetRank);
                failureCount.incrementAndGet();
                return null;
            }

            var requestBuilder = RefinementRequest.newBuilder()
                .setRequesterRank(currentRank)
                .setRequesterTreeId(treeId)
                .setRoundNumber(roundNumber)
                .setTreeLevel(treeLevel)
                .setTimestamp(clock.currentTimeMillis());

            // Add boundary keys if specified
            if (boundaryKeys != null && !boundaryKeys.isEmpty()) {
                requestBuilder.addAllBoundaryKeys(boundaryKeys);
            }

            var request = requestBuilder.build();
            var response = bounded(stub).requestRefinement(request);
            if (rejectRanks("refinement response", targetRank, RankBounds.badRank(response, maxRank))) {
                return null;
            }

            log.debug("Received {} ghost elements from rank {} for refinement",
                     response.getGhostElementsCount(), targetRank);

            return response;

        } catch (StatusRuntimeException e) {
            log.error("Failed to request refinement from rank {}: {}", targetRank, e.getStatus());
            failureCount.incrementAndGet();
            return null;
        }
    }

    /** True, and counted as a failure, when the response carries a rank outside {@code [0, maxRank]}. */
    private boolean rejectRanks(String what, int targetRank, String bad) {
        if (bad == null) {
            return false;
        }
        log.error("Rejecting {} from rank {}: {} is not in [0, {}]", what, targetRank, bad, maxRank);
        failureCount.incrementAndGet();
        return true;
    }

    /**
     * Exchanges 2:1 balance violations with a remote partition during butterfly pattern rounds.
     * Implements bidirectional exchange: sends this partition's violations and receives partner's.
     *
     * @param batch the violation batch to exchange
     * @return violation batch from partner, or null if exchange fails
     */
    public ViolationBatch exchangeViolations(ViolationBatch batch) {
        try {
            var targetRank = batch.getResponderRank();
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                log.warn("No connection available to rank {} for violation exchange", targetRank);
                failureCount.incrementAndGet();
                return null;
            }

            var responseBatch = bounded(stub).exchangeViolations(batch);
            var bad = RankBounds.badRank(responseBatch, maxRank);
            if (bad != null) {
                log.error("Rejecting violation batch from rank {}: {} is not in [0, {}]", targetRank, bad, maxRank);
                throw Status.INTERNAL.withDescription("violation response rejected: " + bad + " is not in [0, "
                                                      + maxRank + "]").asRuntimeException();
            }

            log.debug("Exchanged {} violations with rank {} in round {}, received {} violations back",
                     batch.getViolationsCount(), targetRank, batch.getRoundNumber(),
                     responseBatch.getViolationsCount());

            return responseBatch;

        } catch (StatusRuntimeException e) {
            log.error("Failed to exchange violations with rank {}: {}",
                     batch.getResponderRank(), e.getStatus());
            failureCount.incrementAndGet();
            throw e; // Rethrow for caller to handle retry logic
        }
    }

    /**
     * Requests refinement asynchronously using virtual threads.
     *
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to request refinement for
     * @param roundNumber the balance round number
     * @param treeLevel the tree level requiring refinement
     * @param boundaryKeys specific boundary keys to refine (optional)
     * @return CompletableFuture with the refinement response. Cancelling it cancels the call to the remote process,
     *         which otherwise ends at the deadline of {@link #setCallTimeout}
     */
    public CompletableFuture<RefinementResponse> requestRefinementAsync(
            int targetRank, long treeId, int roundNumber, int treeLevel, List<SpatialKey> boundaryKeys) {
        var call = Context.current().withCancellation();
        var response = CompletableFuture.supplyAsync(() -> {
            var previous = call.attach();
            try {
                return requestRefinement(targetRank, treeId, roundNumber, treeLevel, boundaryKeys);
            } finally {
                call.detach(previous);
            }
        }, virtualExecutor);
        // Also releases the context of a call that completed
        response.whenComplete((r, t) -> call.cancel(null));
        return response;
    }

    /**
     * Batches multiple refinement requests and sends them together.
     * This method adds the request to a batch queue and returns a future.
     *
     * <p>A batch has one deadline of {@link #setCallTimeout}, from when it is sent: its requests are made one after
     * another, and those the deadline overtakes fail. Cancelling a returned future cancels its call, or keeps it from
     * being made.
     *
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to request refinement for
     * @param roundNumber the balance round number
     * @param treeLevel the tree level requiring refinement
     * @param boundaryKeys specific boundary keys to refine (optional)
     * @return CompletableFuture with the refinement response
     */
    public CompletableFuture<RefinementResponse> requestRefinementBatched(
            int targetRank, long treeId, int roundNumber, int treeLevel, List<SpatialKey> boundaryKeys) {

        batchedRequestCount.incrementAndGet();

        var queue = batchQueues.computeIfAbsent(targetRank,
            rank -> new BatchQueue(rank, batchSize, batchTimeoutMillis, batchScheduler));

        var future = new CompletableFuture<RefinementResponse>();
        var request = RefinementRequest.newBuilder()
            .setRequesterRank(currentRank)
            .setRequesterTreeId(treeId)
            .setRoundNumber(roundNumber)
            .setTreeLevel(treeLevel)
            .setTimestamp(clock.currentTimeMillis());

        if (boundaryKeys != null && !boundaryKeys.isEmpty()) {
            request.addAllBoundaryKeys(boundaryKeys);
        }

        queue.add(new BatchedRequest(request.build(), future));

        return future;
    }

    /**
     * Initiates balance coordination with a remote process.
     *
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to coordinate balance for
     * @param totalPartitions total number of partitions
     * @param maxRounds maximum number of balance rounds
     * @param refinementThreshold imbalance tolerance threshold
     * @return the coordination response, or null if request fails
     */
    public BalanceCoordinationResponse coordinateBalance(int targetRank, long treeId,
                                                        int totalPartitions, int maxRounds,
                                                        float refinementThreshold) {
        coordinationCount.incrementAndGet();

        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                log.warn("No connection available to rank {}", targetRank);
                failureCount.incrementAndGet();
                return null;
            }

            var request = BalanceCoordinationRequest.newBuilder()
                .setInitiatorRank(currentRank)
                .setInitiatorTreeId(treeId)
                .setTotalPartitions(totalPartitions)
                .setMaxRounds(maxRounds)
                .setRefinementThreshold(refinementThreshold)
                .build();

            var response = bounded(stub).coordinateBalance(request);

            log.debug("Coordination with rank {} {}: assigned round {}",
                     targetRank,
                     response.getCoordinationAccepted() ? "accepted" : "rejected",
                     response.getAssignedRound());

            return response;

        } catch (StatusRuntimeException e) {
            log.error("Failed to coordinate balance with rank {}: {}", targetRank, e.getStatus());
            failureCount.incrementAndGet();
            return null;
        }
    }

    /**
     * Gets balance statistics from a remote process.
     *
     * @param targetRank the rank of the target process
     * @return the balance statistics, or null if request fails
     */
    public BalanceStatistics getRemoteStatistics(int targetRank) {
        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                return null;
            }

            var request = BalanceCoordinationRequest.newBuilder()
                .setInitiatorRank(currentRank)
                .setInitiatorTreeId(0L)
                .setTotalPartitions(1)
                .setMaxRounds(1)
                .setRefinementThreshold(0.2f)
                .build();

            var statistics = bounded(stub).getBalanceStatistics(request);
            if (rejectRanks("statistics response", targetRank, RankBounds.badRank(statistics, maxRank))) {
                return null;
            }
            return statistics;

        } catch (StatusRuntimeException e) {
            log.error("Failed to get stats from rank {}: {}", targetRank, e.getStatus());
            return null;
        }
    }

    /**
     * Starts a streaming connection for real-time balance updates.
     *
     * @param targetRank the rank of the target process
     * @param updateHandler handler for processing incoming updates
     * @param errorHandler handler for processing errors
     * @return stream ID for managing the connection
     */
    public String startStreaming(int targetRank,
                                Consumer<BalanceStatistics> updateHandler,
                                Consumer<Throwable> errorHandler) {
        // Monotonic stream sequence for a collision-free id — a wall-clock timestamp collides at sub-ms rates and
        // violates the Clock-injection mandate (Luciferase-mt7hi). Mirror of GhostServiceClient L307-309.
        long streamSeq = streamCount.incrementAndGet();

        var streamId = "stream-" + targetRank + "-" + streamSeq;

        virtualExecutor.submit(() -> {
            try {
                var stub = getAsyncStub(targetRank);
                if (stub == null) {
                    log.warn("No async connection available to rank {}", targetRank);
                    errorHandler.accept(new RuntimeException("No connection to rank " + targetRank));
                    return;
                }

                var responseObserver = new StreamObserver<BalanceStatistics>() {
                    @Override
                    public void onNext(BalanceStatistics stats) {
                        var bad = RankBounds.badRank(stats, maxRank);
                        if (bad != null) {
                            log.error("Dropping statistics from rank {}: {} is not in [0, {}]", targetRank, bad,
                                      maxRank);
                            failureCount.incrementAndGet();
                            errorHandler.accept(new IllegalStateException("statistics rejected: " + bad));
                            return;
                        }
                        updateHandler.accept(stats);
                    }

                    @Override
                    public void onError(Throwable t) {
                        log.error("Streaming error to rank {}: {}", targetRank, t.getMessage());
                        activeStreams.remove(streamId);
                        errorHandler.accept(t);
                    }

                    @Override
                    public void onCompleted() {
                        log.debug("Streaming to rank {} completed", targetRank);
                        activeStreams.remove(streamId);
                    }
                };

                var requestObserver = stub.streamBalanceUpdates(responseObserver);
                var connection = new StreamingConnection(targetRank, requestObserver, updateHandler);
                activeStreams.put(streamId, connection);

                log.debug("Started streaming connection {} to rank {}", streamId, targetRank);

            } catch (Exception e) {
                log.error("Failed to start streaming to rank {}: {}", targetRank, e.getMessage(), e);
                errorHandler.accept(e);
            }
        });

        return streamId;
    }

    /**
     * Sends a balance statistics update through an active stream.
     *
     * @param streamId the stream identifier
     * @param stats the balance statistics to send
     * @return true if sent successfully, false otherwise
     */
    public boolean sendStreamUpdate(String streamId, BalanceStatistics stats) {
        var connection = activeStreams.get(streamId);
        if (connection == null) {
            log.warn("No active stream found with ID: {}", streamId);
            return false;
        }

        try {
            connection.requestObserver.onNext(stats);
            return true;
        } catch (Exception e) {
            log.error("Failed to send stream update on {}: {}", streamId, e.getMessage());
            return false;
        }
    }

    /**
     * Closes a streaming connection.
     *
     * @param streamId the stream identifier
     */
    public void closeStream(String streamId) {
        var connection = activeStreams.remove(streamId);
        if (connection != null) {
            try {
                connection.requestObserver.onCompleted();
                log.debug("Closed streaming connection: {}", streamId);
            } catch (Exception e) {
                log.warn("Error closing stream {}: {}", streamId, e.getMessage());
            }
        }
    }

    /**
     * Gets or creates a blocking stub for the specified rank.
     */
    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub getBlockingStub(int targetRank) {
        return blockingStubs.computeIfAbsent(targetRank, rank -> {
            var channel = getChannel(rank);
            return channel != null ? BalanceCoordinatorGrpc.newBlockingStub(channel) : null;
        });
    }

    /**
     * Gets or creates an async stub for the specified rank.
     */
    private BalanceCoordinatorGrpc.BalanceCoordinatorStub getAsyncStub(int targetRank) {
        return asyncStubs.computeIfAbsent(targetRank, rank -> {
            var channel = getChannel(rank);
            return channel != null ? BalanceCoordinatorGrpc.newStub(channel) : null;
        });
    }

    /**
     * Gets or creates a channel for the specified rank.
     */
    private ManagedChannel getChannel(int targetRank) {
        return channels.computeIfAbsent(targetRank, rank -> {
            var endpoint = serviceDiscovery.getEndpoint(rank);
            if (endpoint == null) {
                log.warn("No endpoint found for rank {}", rank);
                return null;
            }

            log.debug("Creating channel to rank {} at {}", rank, endpoint);
            // RDR-005: the caller supplies the credentials (mTLS, or the logged plaintext opt-out); there is no
            // default. endpoint is a host:port target; TlsTransport resolves it with the default name resolver, as
            // ManagedChannelBuilder.forTarget does.
            return TlsTransport.channelBuilder(endpoint, channelCredentials, channelClock)
                .keepAliveTime(30, TimeUnit.SECONDS)
                .keepAliveTimeout(5, TimeUnit.SECONDS)
                .keepAliveWithoutCalls(true)
                .maxInboundMessageSize(com.hellblazer.luciferase.common.grpc.GrpcServerHardening
                                           .DEFAULT_MAX_INBOUND_MESSAGE_BYTES)
                .build();
        });
    }

    /**
     * Gets client statistics for monitoring.
     *
     * @return map of statistics
     */
    public Map<String, Object> getClientStats() {
        return Map.of(
            "rank", currentRank,
            "requestCount", requestCount.get(),
            "coordinationCount", coordinationCount.get(),
            "streamCount", streamCount.get(),
            "failureCount", failureCount.get(),
            "batchedRequestCount", batchedRequestCount.get(),
            "activeStreams", activeStreams.size(),
            "activeChannels", channels.size()
        );
    }

    /**
     * Shuts down the client and closes all connections.
     */
    public void shutdown() {
        log.info("Shutting down BalanceCoordinatorClient for rank {}", currentRank);

        // Shutdown all batch queues: their pending requests are submitted to the virtual executor
        batchQueues.values().forEach(BatchQueue::shutdown);
        batchQueues.clear();

        // Let what was submitted be sent while the channels and stubs are still there
        // (long window: virtual threads may be mid-call)
        virtualExecutor.shutdown();
        try {
            if (!virtualExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                virtualExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            virtualExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // Close all active streams
        activeStreams.keySet().forEach(this::closeStream);

        // Shutdown all channels
        channels.values().forEach(channel -> {
            try {
                channel.shutdown();
                if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        });

        channels.clear();
        blockingStubs.clear();
        asyncStubs.clear();

        // Shutdown shared batch scheduler (after BatchQueue.flush() completes in batchQueues drain above)
        batchScheduler.shutdown();
        try {
            if (!batchScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                batchScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            batchScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Represents an active streaming connection.
     */
    private static class StreamingConnection {
        final int targetRank;
        final StreamObserver<BalanceStatistics> requestObserver;
        final Consumer<BalanceStatistics> updateHandler;

        StreamingConnection(int targetRank,
                          StreamObserver<BalanceStatistics> requestObserver,
                          Consumer<BalanceStatistics> updateHandler) {
            this.targetRank = targetRank;
            this.requestObserver = requestObserver;
            this.updateHandler = updateHandler;
        }
    }

    /**
     * Represents a batched request with its completion future.
     */
    private static class BatchedRequest {
        final RefinementRequest request;
        final CompletableFuture<RefinementResponse> future;
        // The context its call is made in, which a cancel of the future cancels
        final Context.CancellableContext call = Context.current().withCancellation();

        BatchedRequest(RefinementRequest request, CompletableFuture<RefinementResponse> future) {
            this.request = request;
            this.future = future;
            // Also releases the context of a call that completed
            future.whenComplete((r, t) -> call.cancel(null));
        }
    }

    /**
     * Manages batching of refinement requests for a specific rank.
     * Uses a shared ScheduledExecutorService to avoid per-queue thread leak (Luciferase-7wzml.87).
     */
    private class BatchQueue {
        private final int targetRank;
        private final int maxBatchSize;
        private final long timeoutMillis;
        private final List<BatchedRequest> queue;
        private final ScheduledExecutorService scheduler;
        private ScheduledFuture<?> timeoutTask;

        BatchQueue(int targetRank, int maxBatchSize, long timeoutMillis, ScheduledExecutorService scheduler) {
            this.targetRank = targetRank;
            this.maxBatchSize = maxBatchSize;
            this.timeoutMillis = timeoutMillis;
            this.queue = new ArrayList<>();
            this.scheduler = scheduler;
        }

        synchronized void add(BatchedRequest request) {
            queue.add(request);

            // Schedule timeout if this is the first request
            if (queue.size() == 1) {
                timeoutTask = scheduler.schedule(this::flush, timeoutMillis, TimeUnit.MILLISECONDS);
            }

            // Flush if batch is full
            if (queue.size() >= maxBatchSize) {
                if (timeoutTask != null) {
                    timeoutTask.cancel(false);
                }
                flush();
            }
        }

        synchronized void flush() {
            if (queue.isEmpty()) {
                return;
            }

            var batch = new ArrayList<>(queue);
            queue.clear();

            log.debug("Flushing batch of {} refinement requests to rank {}", batch.size(), targetRank);

            // Process each request individually (could be optimized with batch RPC in future)
            var deadline = Deadline.after(TimeUnit.NANOSECONDS.convert(callTimeout), TimeUnit.NANOSECONDS);
            submitOrFail(batch, () -> {
                for (var batchedReq : batch) {
                    if (batchedReq.future.isDone()) {
                        continue; // cancelled before its turn
                    }
                    var previous = batchedReq.call.attach();
                    try {
                        var stub = getBlockingStub(targetRank);
                        if (stub == null) {
                            batchedReq.future.completeExceptionally(
                                new RuntimeException("No connection to rank " + targetRank));
                            continue;
                        }

                        var response = stub.withDeadline(deadline).requestRefinement(batchedReq.request);
                        var bad = RankBounds.badRank(response, maxRank);
                        if (bad != null) {
                            log.error("Rejecting refinement response from rank {}: {} is not in [0, {}]", targetRank,
                                      bad, maxRank);
                            failureCount.incrementAndGet();
                            batchedReq.future.completeExceptionally(
                                new IllegalStateException("refinement response rejected: " + bad));
                            continue;
                        }
                        batchedReq.future.complete(response);
                    } catch (Exception e) {
                        batchedReq.future.completeExceptionally(e);
                    } finally {
                        batchedReq.call.detach(previous);
                    }
                }
            });
        }

        /**
         * Send a batch on the virtual executor. A batch that cannot be submitted, or whose sending ends in a throw,
         * has its unanswered requests failed: nothing else will complete them, and nobody reads the task's future.
         */
        private void submitOrFail(List<BatchedRequest> batch, Runnable send) {
            try {
                virtualExecutor.submit(() -> {
                    try {
                        send.run();
                    } catch (RuntimeException | Error e) {
                        fail(batch, e);
                        throw e;
                    }
                });
            } catch (RuntimeException | Error e) {
                fail(batch, e);
                if (e instanceof Error error) {
                    throw error;
                }
            }
        }

        private void fail(List<BatchedRequest> batch, Throwable e) {
            log.error("Could not send a batch of {} refinement requests to rank {}", batch.size(), targetRank, e);
            batch.forEach(batchedReq -> batchedReq.future.completeExceptionally(e));
        }

        void shutdown() {
            // Flush any pending requests; do NOT shut down the shared scheduler here —
            // the owning BalanceCoordinatorClient.shutdown() owns the scheduler lifecycle.
            flush();
        }
    }

    /**
     * Interface for service discovery mechanism.
     */
    public interface ServiceDiscovery {

        /**
         * Gets the gRPC endpoint for a specific process rank.
         *
         * @param rank the process rank
         * @return the endpoint (host:port), or null if not found
         */
        String getEndpoint(int rank);

        /**
         * Registers this process's endpoint.
         *
         * @param rank the process rank
         * @param endpoint the endpoint (host:port)
         */
        void registerEndpoint(int rank, String endpoint);

        /**
         * Gets all known endpoints.
         *
         * @return map of rank to endpoint
         */
        Map<Integer, String> getAllEndpoints();
    }
}
