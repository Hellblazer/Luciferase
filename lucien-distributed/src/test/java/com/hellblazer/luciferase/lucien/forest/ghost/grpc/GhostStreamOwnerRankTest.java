/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostAck;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRemoval;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostUpdate;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rank a streamed ghost element carries (Luciferase-06ujn): {@code GhostElement.owner_rank} on an insert or an
 * update is range-checked before the element is converted or stored, and an out-of-range rank ends the stream with
 * {@code INVALID_ARGUMENT}. A removal carries no rank.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GhostStreamOwnerRankTest {

    private static final int MAX_RANK = 10;

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    private final AtomicInteger inserted = new AtomicInteger();
    private final AtomicInteger updated  = new AtomicInteger();

    private Server                                    server;
    private ManagedChannel                            channel;
    private GhostExchangeGrpc.GhostExchangeStub       stub;
    private GhostExchangeServiceImpl<MortonKey, LongEntityID, String> service;

    @BeforeEach
    void start() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(
            com.hellblazer.luciferase.lucien.forest.ghost.GhostType.FACES);
        var provider = new GhostExchangeServiceImpl.GhostLayerProvider<MortonKey, LongEntityID, String>() {
            @Override public GhostLayer<MortonKey, LongEntityID, String> getGhostLayer(long treeId) { return layer; }
            @Override public int getCurrentRank() { return 0; }
            @Override public void addGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { inserted.incrementAndGet(); }
            @Override public void updateGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { updated.incrementAndGet(); }
            @Override public boolean removeGhostElement(String entityId, long treeId) { return true; }
            @Override public StatsResponse getGlobalStats() { return StatsResponse.getDefaultInstance(); }
        };
        service = new GhostExchangeServiceImpl<>(provider, SERIALIZER, LongEntityID.class, MAX_RANK);
        var name = "ghost-stream-rank-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        stub = GhostExchangeGrpc.newStub(channel);
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdownNow();
        channel.awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
        service.shutdown();
    }

    @Test
    void anInsertOrUpdateWithAnOwnerRankInTheBoundIsStored() throws Exception {
        assertTrue(assertInstanceOf(GhostAck.class, send(insert(MAX_RANK))).getSuccess());
        assertTrue(assertInstanceOf(GhostAck.class, send(update(0))).getSuccess());
        assertEquals(1, inserted.get());
        assertEquals(1, updated.get());
    }

    @Test
    void anInsertWithAnOwnerRankOutsideTheBoundEndsTheStreamAndStoresNothing() throws Exception {
        assertRejected(send(insert(MAX_RANK + 1)));
        assertRejected(send(insert(-1)));
        assertEquals(0, inserted.get(), "nothing is stored for an out-of-range owner_rank");
    }

    @Test
    void anUpdateWithAnOwnerRankOutsideTheBoundEndsTheStreamAndStoresNothing() throws Exception {
        assertRejected(send(update(MAX_RANK + 1)));
        assertRejected(send(update(-1)));
        assertEquals(0, updated.get(), "nothing is updated for an out-of-range owner_rank");
    }

    @Test
    void aRemovalCarriesNoRankAndIsNotRejected() throws Exception {
        var removal = GhostUpdate.newBuilder().setRemove(GhostRemoval.newBuilder().setEntityId("1").setSourceTreeId(1L))
                                 .build();
        assertInstanceOf(GhostAck.class, send(removal));
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private static void assertRejected(Object outcome) {
        var error = assertInstanceOf(StatusRuntimeException.class, outcome, "the stream ends with an error");
        assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
        assertTrue(error.getStatus().getDescription().contains("owner_rank"), error.getStatus().getDescription());
    }

    /** Opens a stream, sends one update, and returns the first ack or the error that ended the stream. */
    private Object send(GhostUpdate update) throws Exception {
        var outcome = new CompletableFuture<Object>();
        var requests = stub.streamGhostUpdates(new StreamObserver<GhostAck>() {
            @Override public void onNext(GhostAck ack) { outcome.complete(ack); }
            @Override public void onError(Throwable t) { outcome.complete(t); }
            @Override public void onCompleted() { outcome.complete("completed"); }
        });
        requests.onNext(update);
        var result = outcome.get(20, TimeUnit.SECONDS);
        if (!(result instanceof Throwable)) {
            requests.onCompleted();
        }
        return result;
    }

    private static GhostUpdate insert(int ownerRank) throws Exception {
        return GhostUpdate.newBuilder().setInsert(element(ownerRank)).build();
    }

    private static GhostUpdate update(int ownerRank) throws Exception {
        return GhostUpdate.newBuilder().setUpdate(element(ownerRank)).build();
    }

    private static com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement element(int ownerRank)
    throws Exception {
        var element = new GhostElement<MortonKey, LongEntityID, String>(new MortonKey(0x40L, (byte) 3),
                                                                       new LongEntityID(1L), "e", new Point3f(1, 2, 3),
                                                                       ownerRank, 1L);
        return ProtobufConverters.ghostElementToProtobuf(element, SERIALIZER, 1_000L);
    }
}
