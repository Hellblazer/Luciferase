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

package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.distributed.RankBounds;
import com.hellblazer.luciferase.lucien.distributed.TlsTransport;
import com.hellblazer.luciferase.lucien.distributed.TransportSecurity;
import com.hellblazer.luciferase.common.grpc.GrpcServerHardening;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostExchange;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.*;

import java.util.ArrayList;
import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.Context;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Client for communicating with remote GhostExchange services using virtual threads.
 * 
 * This client provides synchronous and asynchronous methods for requesting ghost
 * elements, streaming updates, and performing bulk synchronization with remote
 * processes. It uses connection pooling and virtual threads for scalability.
 * 
 * @param <Key> the type of spatial key used by the spatial index
 * @param <ID> the type of entity identifier
 * @param <Content> the type of content stored in entities
 * 
 * @author Hal Hildebrand
 */
public class GhostServiceClient<Key extends SpatialKey<Key>, ID extends EntityID, Content>
        implements GhostExchange<Key, ID, Content> {
    
    /** The deadline of a ghost request or sync unless {@link #setRequestTimeout} sets another. */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** The deadline of a statistics request unless {@link #setStatsTimeout} sets another. */
    public static final Duration DEFAULT_STATS_TIMEOUT = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(GhostServiceClient.class);
    
    // Connection management
    private final Map<Integer, ManagedChannel> channels;
    private final Map<Integer, GhostExchangeGrpc.GhostExchangeBlockingStub> blockingStubs;
    private final Map<Integer, GhostExchangeGrpc.GhostExchangeStub> asyncStubs;
    
    // Configuration
    private final int currentRank;
    private final ContentSerializer<Content> contentSerializer;
    private final Class<ID> entityIdClass;
    private final ServiceDiscovery serviceDiscovery;
    private final ChannelCredentials channelCredentials;
    private final int maxRank;
    // The largest reply a channel takes
    private final int maxInboundMessageBytes;

    // the time source of the channels' peer rechecks (injectable for testing); read when a channel is first built
    private volatile Clock clock = Clock.system();
    // what a channel is built with, so that setClock reaches the channels already cached
    private final Clock channelClock = new DelegatingClock(() -> clock);

    /**
     * Sets the clock the channels' re-verification of a server runs on, for the channels already built too.
     *
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
    }

    // Virtual thread executor for concurrent operations
    private final ExecutorService virtualExecutor;

    // The deadline of each call to a remote process
    private volatile Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
    private volatile Duration statsTimeout = DEFAULT_STATS_TIMEOUT;

    /**
     * Sets the deadline of each ghost request and sync.
     *
     * @param timeout the deadline, positive
     */
    public void setRequestTimeout(Duration timeout) {
        this.requestTimeout = requirePositive(timeout);
    }

    /**
     * Sets the deadline of each statistics request.
     *
     * @param timeout the deadline, positive
     */
    public void setStatsTimeout(Duration timeout) {
        this.statsTimeout = requirePositive(timeout);
    }

    static Duration requirePositive(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        return timeout;
    }
    
    // Statistics
    private final AtomicLong requestCount;
    private final AtomicLong syncCount;
    private final AtomicLong streamCount;
    private final AtomicLong failureCount;
    
    // Active streaming connections
    private final Map<String, StreamingConnection> activeStreams;
    
    /**
     * Creates a new ghost service client with explicit outbound channel credentials (RDR-005).
     *
     * @param currentRank the rank of this process
     * @param contentSerializer serializer for content objects
     * @param entityIdClass class for entity ID deserialization
     * @param serviceDiscovery service discovery mechanism
     * @param channelCredentials transport credentials for outbound channels —
     *        {@code GrpcCredentialFactory.mtlsChannel(...)} for mTLS, or
     *        {@code GrpcCredentialFactory.insecureChannel()} to opt out for tests and loopback development
     *        (logged at WARN); {@code null} is refused
     */
    public GhostServiceClient(int currentRank,
                             ContentSerializer<Content> contentSerializer,
                             Class<ID> entityIdClass,
                             ServiceDiscovery serviceDiscovery,
                             ChannelCredentials channelCredentials) {
        this(currentRank, contentSerializer, entityIdClass, serviceDiscovery, channelCredentials,
             RankBounds.DEFAULT_MAX_RANK);
    }

    /**
     * Creates a new ghost service client that rejects a response carrying a rank above {@code maxRank}.
     *
     * @param maxRank largest rank a response may carry (an {@code owner_rank}, a {@code source_rank}, or a key of a
     *        per-rank map); a response with a rank outside {@code [0, maxRank]} is rejected whole, before any element
     *        of it is converted or returned
     * @see #GhostServiceClient(int, ContentSerializer, Class, ServiceDiscovery, ChannelCredentials)
     */
    public GhostServiceClient(int currentRank,
                             ContentSerializer<Content> contentSerializer,
                             Class<ID> entityIdClass,
                             ServiceDiscovery serviceDiscovery,
                             ChannelCredentials channelCredentials,
                             int maxRank) {
        this(currentRank, contentSerializer, entityIdClass, serviceDiscovery, channelCredentials, maxRank,
             GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES);
    }

    /**
     * Creates a new ghost service client with an explicit bound on the size of a reply.
     *
     * @param maxInboundMessageBytes the largest reply accepted, positive; a larger one fails its call. The other
     *        constructors use {@link GrpcServerHardening#DEFAULT_MAX_INBOUND_MESSAGE_BYTES}
     * @see #GhostServiceClient(int, ContentSerializer, Class, ServiceDiscovery, ChannelCredentials, int)
     */
    public GhostServiceClient(int currentRank,
                             ContentSerializer<Content> contentSerializer,
                             Class<ID> entityIdClass,
                             ServiceDiscovery serviceDiscovery,
                             ChannelCredentials channelCredentials,
                             int maxRank,
                             int maxInboundMessageBytes) {
        if (maxInboundMessageBytes <= 0) {
            throw new IllegalArgumentException("maxInboundMessageBytes must be positive: " + maxInboundMessageBytes);
        }
        this.maxInboundMessageBytes = maxInboundMessageBytes;
        this.maxRank = RankBounds.requireValidMaxRank(maxRank);
        this.currentRank = currentRank;
        this.contentSerializer = contentSerializer;
        this.entityIdClass = entityIdClass;
        this.serviceDiscovery = serviceDiscovery;
        this.channelCredentials = TransportSecurity.requireChannelCredentials(
            "GhostServiceClient rank " + currentRank, channelCredentials);
        this.channels = new ConcurrentHashMap<>();
        this.blockingStubs = new ConcurrentHashMap<>();
        this.asyncStubs = new ConcurrentHashMap<>();
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.requestCount = new AtomicLong(0);
        this.syncCount = new AtomicLong(0);
        this.streamCount = new AtomicLong(0);
        this.failureCount = new AtomicLong(0);
        this.activeStreams = new ConcurrentHashMap<>();
        
        log.info("GhostServiceClient initialized for rank {} with content type: {}", 
                currentRank, contentSerializer.getContentType());
    }
    
    /**
     * Requests ghost elements from a remote process synchronously.
     * 
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to request ghosts for
     * @param ghostType the type of ghosts to request
     * @param boundaryKeys specific boundary keys to request (optional)
     * @return the ghost batch response, or null if request fails
     */
    public GhostBatch requestGhosts(int targetRank, long treeId, com.hellblazer.luciferase.lucien.forest.ghost.GhostType ghostType, 
                                   List<Key> boundaryKeys) {
        requestCount.incrementAndGet();
        
        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                log.warn("No connection available to rank {}", targetRank);
                failureCount.incrementAndGet();
                return null;
            }
            
            var requestBuilder = GhostRequest.newBuilder()
                .setRequesterRank(currentRank)
                .setRequesterTreeId(treeId)
                .setGhostType(convertGhostType(ghostType));
            
            // Add boundary keys if specified
            if (boundaryKeys != null && !boundaryKeys.isEmpty()) {
                for (var key : boundaryKeys) {
                    requestBuilder.addBoundaryKeys(ProtobufConverters.spatialKeyToProtobuf(key));
                }
            }
            
            var request = requestBuilder.build();
            var response = stub.withDeadlineAfter(requestTimeout.toNanos(), TimeUnit.NANOSECONDS)
                               .requestGhosts(request);
            if (rejectRanks("ghost batch", targetRank, RankBounds.badRank(response, maxRank))) {
                return null;
            }
            
            log.debug("Received {} ghost elements from rank {}", 
                     response.getElementsCount(), targetRank);
            
            return response;
            
        } catch (StatusRuntimeException e) {
            log.error("Failed to request ghosts from rank {}: {}", targetRank, e.getStatus());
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
     * Requests ghost elements from a remote process, returning domain objects.
     *
     * <p>This is the {@link GhostExchange} implementation. It calls the proto-returning
     * {@link #requestGhosts} internally and converts each element verbatim. Per-element try/catch is
     * load-bearing: one malformed proto logs and continues, it does NOT abort the whole batch.
     *
     * @param targetRank   the rank of the target process
     * @param treeId       the tree ID to request ghosts for (threaded verbatim into each GhostElement)
     * @param ghostType    the type of ghosts to request
     * @param boundaryKeys specific boundary keys to request
     * @return list of domain ghost elements, or {@code null} if the batch request fails
     */
    @Override
    public List<GhostElement<Key, ID, Content>> requestGhostElements(
            int targetRank, long treeId, GhostType ghostType, List<Key> boundaryKeys) {
        // treeId is the REQUESTER's tree id (threaded into the GhostRequest). Each returned element's globalTreeId
        // is the element's own origin tree, taken from the proto by the converter — not this arg (Luciferase-7pias).
        var batch = requestGhosts(targetRank, treeId, ghostType, boundaryKeys);
        if (batch == null) {
            // Preserve old null-batch path so caller's "Failed to fetch" log fires identically.
            return null;
        }
        var elements = new ArrayList<GhostElement<Key, ID, Content>>();
        var total = batch.getElementsList().size();
        for (var proto : batch.getElementsList()) {
            // PER-ELEMENT try/catch is LOAD-BEARING: one malformed proto must NOT abort the whole
            // batch — log and continue.
            try {
                // Luciferase-7pias (RDR-004 D3 class): dispatch entity-id by the injected entityIdClass and run
                // contentSerializer via the shared converter — never hardcode UUIDEntityID / cast raw bytes, which
                // silently drops every LongEntityID or non-byte[] element. Same path the server uses.
                elements.add(ProtobufConverters.<Key, ID, Content>ghostElementFromProtobuf(
                        proto, contentSerializer, entityIdClass));
            } catch (ProtobufConverters.UnsupportedEntityIdTypeException e) {
                // Whole-batch config error (Luciferase-m2k3u): every element would fail identically, so surface it
                // loudly rather than silently dropping the entire batch one swallowed element at a time.
                throw e;
            } catch (Exception e) {
                log.error("Error processing received ghost element: {}", e.getMessage(), e);
            }
        }
        // Wholesale-unparseable guard (Luciferase-7wzml.90): if the peer sent a non-empty batch and
        // every element failed to parse, treat the batch as a delivery failure (return null) so the
        // caller's "Failed to fetch" path fires — a fully-corrupt batch must not be indistinguishable
        // from a legitimately empty ghost set.
        if (total > 0 && elements.isEmpty()) {
            log.error("All {} ghost element(s) in batch from rank {} failed to parse; treating as request failure",
                      total, targetRank);
            return null;
        }
        return elements;
    }

    /**
     * Requests ghost elements asynchronously using virtual threads.
     *
     * @param targetRank the rank of the target process
     * @param treeId the tree ID to request ghosts for
     * @param ghostType the type of ghosts to request
     * @param boundaryKeys specific boundary keys to request (optional)
     * @return CompletableFuture with the ghost batch response. Cancelling it cancels the call to the remote process
     */
    public CompletableFuture<GhostBatch> requestGhostsAsync(int targetRank, long treeId,
                                                           com.hellblazer.luciferase.lucien.forest.ghost.GhostType ghostType, List<Key> boundaryKeys) {
        return cancellable(() -> requestGhosts(targetRank, treeId, ghostType, boundaryKeys));
    }

    /**
     * Fetch all of what a rank has published of a tree. The future fails unless the whole publication was read: it
     * fails if the rank cannot be reached, has published nothing of the tree, or answers with a reply this client does
     * not accept or an element of which cannot be converted. Cancelling it cancels the call.
     */
    CompletableFuture<PublishingGhostChannel.Publication<Key, ID, Content>> fetchPublicationAsync(int targetRank,
                                                                                                long treeId,
                                                                                                GhostType ghostType) {
        return cancellable(() -> fetchPublication(targetRank, treeId, ghostType));
    }

    private PublishingGhostChannel.Publication<Key, ID, Content> fetchPublication(int targetRank, long treeId,
                                                                                 GhostType ghostType) {
        requestCount.incrementAndGet();
        var stub = getBlockingStub(targetRank);
        if (stub == null) {
            throw fetchFailed(targetRank, "no endpoint is known for it", null);
        }
        // No boundary keys: all of it
        var request = GhostRequest.newBuilder()
                                  .setRequesterRank(currentRank)
                                  .setRequesterTreeId(treeId)
                                  .setGhostType(convertGhostType(ghostType))
                                  .build();
        GhostBatch batch;
        try {
            batch = stub.withDeadlineAfter(requestTimeout.toNanos(), TimeUnit.NANOSECONDS).requestGhosts(request);
        } catch (StatusRuntimeException e) {
            throw fetchFailed(targetRank,
                              e.getStatus() + " (this client accepts a reply of up to " + maxInboundMessageBytes
                              + " bytes)", e);
        }
        var badRank = RankBounds.badRank(batch, maxRank);
        if (badRank != null) {
            throw fetchFailed(targetRank, badRank + " is not in [0, " + maxRank + "]", null);
        }
        if (batch.getSourceRank() != targetRank) {
            throw fetchFailed(targetRank, "the reply is from rank " + batch.getSourceRank(), null);
        }
        var version = PublishedGhostLayer.versionOf(batch);
        if (version.isEmpty()) {
            throw fetchFailed(targetRank, "it has published nothing for tree " + treeId, null);
        }
        // Every element or none: one dropped here would be a ghost lost from the rank's set
        var ghosts = new ArrayList<GhostElement<Key, ID, Content>>(batch.getElementsCount());
        for (var proto : batch.getElementsList()) {
            try {
                ghosts.add(ProtobufConverters.<Key, ID, Content>ghostElementFromProtobuf(proto, contentSerializer,
                                                                                        entityIdClass));
            } catch (ContentSerializer.SerializationException | RuntimeException e) {
                throw fetchFailed(targetRank, "element " + (ghosts.size() + 1) + " of " + batch.getElementsCount()
                                  + " cannot be read: " + e.getMessage(), e);
            }
        }
        return new PublishingGhostChannel.Publication<>(version.getAsLong(), ghosts);
    }

    private IllegalStateException fetchFailed(int targetRank, String why, Throwable cause) {
        failureCount.incrementAndGet();
        return new IllegalStateException("fetch from rank " + targetRank + " failed: " + why, cause);
    }

    CompletableFuture<SyncResponse> syncGhostsAsync(int targetRank, List<Long> treeIds,
                                                    com.hellblazer.luciferase.lucien.forest.ghost.GhostType ghostType) {
        return cancellable(() -> syncGhosts(targetRank, treeIds, ghostType));
    }

    CompletableFuture<StatsResponse> getRemoteStatsAsync(int targetRank) {
        return cancellable(() -> getRemoteStats(targetRank));
    }

    /**
     * Make a blocking call on a virtual thread, in a gRPC context that cancelling the returned future cancels.
     * Cancelling a {@link CompletableFuture} alone would leave the call, and its thread, waiting.
     */
    private <T> CompletableFuture<T> cancellable(Supplier<T> blockingCall) {
        var context = Context.current().withCancellation();
        var response = CompletableFuture.supplyAsync(() -> {
            var previous = context.attach();
            try {
                return blockingCall.get();
            } finally {
                context.detach(previous);
            }
        }, virtualExecutor);
        // Also releases the context of a call that completed
        response.whenComplete((r, t) -> context.cancel(null));
        return response;
    }
    
    /**
     * Performs bulk ghost synchronization with a remote process.
     * 
     * @param targetRank the rank of the target process
     * @param treeIds list of tree IDs to synchronize
     * @param ghostType the type of ghosts to synchronize
     * @return the synchronization response, or null if request fails
     */
    public SyncResponse syncGhosts(int targetRank, List<Long> treeIds, com.hellblazer.luciferase.lucien.forest.ghost.GhostType ghostType) {
        syncCount.incrementAndGet();
        
        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                log.warn("No connection available to rank {}", targetRank);
                failureCount.incrementAndGet();
                return null;
            }
            
            var request = SyncRequest.newBuilder()
                .setRequesterRank(currentRank)
                .addAllTreeIds(treeIds)
                .setGhostType(convertGhostType(ghostType))
                .setSince(com.google.protobuf.Timestamp.newBuilder()
                    .setSeconds(0) // For now, sync all
                    .build())
                .build();
            
            var response = stub.withDeadlineAfter(requestTimeout.toNanos(), TimeUnit.NANOSECONDS)
                               .syncGhosts(request);
            if (rejectRanks("sync response", targetRank, RankBounds.badRank(response, maxRank))) {
                return null;
            }
            
            log.debug("Synchronized {} total elements from rank {} across {} trees", 
                     response.getTotalElements(), targetRank, treeIds.size());
            
            return response;
            
        } catch (StatusRuntimeException e) {
            log.error("Failed to sync ghosts with rank {}: {}", targetRank, e.getStatus());
            failureCount.incrementAndGet();
            return null;
        }
    }
    
    /**
     * Starts a streaming connection for real-time ghost updates.
     * 
     * @param targetRank the rank of the target process
     * @param updateHandler handler for processing incoming updates
     * @param errorHandler handler for processing errors
     * @return stream ID for managing the connection
     */
    public String startStreaming(int targetRank, 
                               Consumer<GhostUpdate> updateHandler,
                               Consumer<Throwable> errorHandler) {
        // Monotonic stream sequence for a collision-free id (within this client instance's lifetime; stream-id
        // uniqueness is connection-scoped) — a wall-clock timestamp collides at sub-ms rates and violates the
        // Clock-injection mandate (Luciferase-mt7hi).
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
                
                var responseObserver = new StreamObserver<GhostAck>() {
                    @Override
                    public void onNext(GhostAck ack) {
                        if (!ack.getSuccess()) {
                            log.warn("Ghost update failed for entity {}: {}", 
                                   ack.getEntityId(), ack.getErrorMessage());
                        }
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
                
                var requestObserver = stub.streamGhostUpdates(responseObserver);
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
     * Sends a ghost update through an active stream.
     * 
     * @param streamId the stream identifier
     * @param update the ghost update to send
     * @return true if sent successfully, false otherwise
     */
    public boolean sendStreamUpdate(String streamId, GhostUpdate update) {
        var connection = activeStreams.get(streamId);
        if (connection == null) {
            log.warn("No active stream found with ID: {}", streamId);
            return false;
        }
        
        try {
            connection.requestObserver.onNext(update);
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
     * Gets statistics from a remote process.
     * 
     * @param targetRank the rank of the target process
     * @return the statistics response, or null if request fails
     */
    public StatsResponse getRemoteStats(int targetRank) {
        try {
            var stub = getBlockingStub(targetRank);
            if (stub == null) {
                return null;
            }
            
            var request = StatsRequest.newBuilder()
                .setRequesterRank(currentRank)
                .build();
            
            var response = stub.withDeadlineAfter(statsTimeout.toNanos(), TimeUnit.NANOSECONDS)
                               .getGhostStats(request);
            if (rejectRanks("stats response", targetRank, RankBounds.badRank(response, maxRank))) {
                return null;
            }
            return response;
            
        } catch (StatusRuntimeException e) {
            log.error("Failed to get stats from rank {}: {}", targetRank, e.getStatus());
            return null;
        }
    }
    
    /**
     * Close the connection to a rank and forget it: the next call to the rank asks the service discovery where it is.
     * Calls already out on the closed connection run on to their end.
     *
     * @param targetRank the rank to forget
     */
    public void forgetRank(int targetRank) {
        // The channel goes first: a stub being made from it is waited for below, and removed with the rest
        var channel = channels.remove(targetRank);
        blockingStubs.remove(targetRank);
        asyncStubs.remove(targetRank);
        if (channel != null) {
            channel.shutdown();
        }
    }

    /**
     * Gets or creates a blocking stub for the specified rank.
     */
    private GhostExchangeGrpc.GhostExchangeBlockingStub getBlockingStub(int targetRank) {
        return blockingStubs.computeIfAbsent(targetRank, rank -> {
            var channel = getChannel(rank);
            return channel != null ? GhostExchangeGrpc.newBlockingStub(channel) : null;
        });
    }
    
    /**
     * Gets or creates an async stub for the specified rank.
     */
    private GhostExchangeGrpc.GhostExchangeStub getAsyncStub(int targetRank) {
        return asyncStubs.computeIfAbsent(targetRank, rank -> {
            var channel = getChannel(rank);
            return channel != null ? GhostExchangeGrpc.newStub(channel) : null;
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
            // RDR-005: the caller supplies the credentials (mTLS, or the logged plaintext opt-out).
            // endpoint is a host:port target, resolved by the default name resolver.
            // Luciferase-onzvy: bound the inbound (response) size on the client. Without this the receiving side has
            // no cap on a SyncResponse, leaving it exposed to a response-amplification DoS from a compromised/buggy
            // peer. Mirrors the server inbound bound (GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES).
            return TlsTransport.channelBuilder(endpoint, channelCredentials, channelClock)
                .keepAliveTime(30, TimeUnit.SECONDS)
                .keepAliveTimeout(5, TimeUnit.SECONDS)
                .keepAliveWithoutCalls(true)
                .maxInboundMessageSize(maxInboundMessageBytes)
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
            "syncCount", syncCount.get(),
            "streamCount", streamCount.get(),
            "failureCount", failureCount.get(),
            "activeStreams", activeStreams.size(),
            "activeChannels", channels.size(),
            "contentType", contentSerializer.getContentType()
        );
    }
    
    /**
     * Shuts down the client and closes all connections.
     */
    public void shutdown() {
        log.info("Shutting down GhostServiceClient for rank {}", currentRank);
        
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
        
        // Shutdown virtual thread executor
        virtualExecutor.shutdown();
    }
    
    /**
     * Represents an active streaming connection.
     */
    private static class StreamingConnection {
        final int targetRank;
        final StreamObserver<GhostUpdate> requestObserver;
        final Consumer<GhostUpdate> updateHandler;
        
        StreamingConnection(int targetRank, 
                          StreamObserver<GhostUpdate> requestObserver,
                          Consumer<GhostUpdate> updateHandler) {
            this.targetRank = targetRank;
            this.requestObserver = requestObserver;
            this.updateHandler = updateHandler;
        }
    }
    
    /**
     * Converts domain GhostType to protobuf GhostType.
     */
    private com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostType convertGhostType(
            com.hellblazer.luciferase.lucien.forest.ghost.GhostType ghostType) {
        return switch (ghostType) {
            case NONE -> com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostType.NONE;
            case FACES -> com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostType.FACES;
            case EDGES -> com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostType.EDGES;
            case VERTICES -> com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostType.VERTICES;
        };
    }
}
