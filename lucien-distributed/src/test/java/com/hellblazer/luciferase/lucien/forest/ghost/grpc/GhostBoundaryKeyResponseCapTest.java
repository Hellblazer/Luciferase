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
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The response cap on the boundary-key path of {@code requestGhosts} (Luciferase-06ujn): up to 65,536 keys, each of
 * which may select many elements and any of which may repeat, must not build a response past the element cap that the
 * all-ghosts path already enforces. The cap is lowered for the test so it can be reached with a handful of elements.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GhostBoundaryKeyResponseCapTest {

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    private static final int ELEMENTS_PER_KEY = 3;
    private static final long CAP = 5;

    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void tearDown() throws Exception {
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aBoundaryKeyResponseOverTheElementCapIsRefused() throws Exception {
        var key = new MortonKey(0x40L, (byte) 3);
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        for (long id = 1; id <= ELEMENTS_PER_KEY; id++) {
            layer.addGhostElement(new GhostElement<>(key, new LongEntityID(id), "e" + id, new Point3f(1, 2, 3), 0, 1L));
        }
        var provider = new GhostExchangeServiceImpl.GhostLayerProvider<MortonKey, LongEntityID, String>() {
            @Override public GhostLayer<MortonKey, LongEntityID, String> getGhostLayer(long treeId) { return layer; }
            @Override public int getCurrentRank() { return 0; }
            @Override public void addGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public void updateGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public boolean removeGhostElement(String entityId, long treeId) { return false; }
            @Override public StatsResponse getGlobalStats() { return StatsResponse.getDefaultInstance(); }
        };
        var service = new GhostExchangeServiceImpl<>(provider, SERIALIZER, LongEntityID.class, 10, CAP);
        var name = "ghost-bk-cap-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var stub = GhostExchangeGrpc.newBlockingStub(channel);

        var protoKey = ProtobufConverters.spatialKeyToProtobuf(key);
        var once = GhostRequest.newBuilder().setRequesterRank(1).setRequesterTreeId(1L).addBoundaryKeys(protoKey).build();
        assertEquals(ELEMENTS_PER_KEY, stub.requestGhosts(once).getElementsCount(),
                     "a response under the cap is served in full");

        // the same key twice selects 6 elements, one more than the cap of 5
        var twice = once.toBuilder().addBoundaryKeys(protoKey).build();
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.requestGhosts(twice));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode(),
                     "the boundary-key path is bounded by the same element cap as the all-ghosts path");
    }
}
