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
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostExchangeServiceImpl;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncRequest;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A request the server rejects for a rank or a cap is counted in {@code rejectedCount}, not in the request counters
 * (Luciferase-06ujn): it is rejected before it is counted, handed to a provider or a task.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RejectedRequestCountTest {

    private static final int MAX_RANK = 10;

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    private ManagedChannel channel;
    private Server         server;
    private Runnable       shutdown = () -> { };

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdownNow();
        channel.awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow();
        server.awaitTermination(5, TimeUnit.SECONDS);
        shutdown.run();
    }

    @Test
    void aRejectedBalanceRequestIsCountedAsRejectedAndNotAsARequest() throws Exception {
        var service = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider(), MAX_RANK);
        shutdown = service::shutdown;
        open(service);
        var stub = BalanceCoordinatorGrpc.newBlockingStub(channel);

        assertThrows(StatusRuntimeException.class, () -> stub.requestRefinement(
            RefinementRequest.newBuilder().setRequesterRank(MAX_RANK + 1).build()));
        assertThrows(StatusRuntimeException.class, () -> stub.coordinateBalance(
            BalanceCoordinationRequest.newBuilder().setInitiatorRank(-1).build()));
        assertThrows(StatusRuntimeException.class, () -> stub.getBalanceStatistics(
            BalanceCoordinationRequest.newBuilder().setInitiatorRank(-1).build()));

        var stats = service.getServiceStats();
        assertEquals(0L, stats.get("requestCount"));
        assertEquals(0L, stats.get("coordinationCount"));
        assertEquals(3L, stats.get("rejectedCount"));

        stub.requestRefinement(RefinementRequest.newBuilder().setRequesterRank(1).build());
        stats = service.getServiceStats();
        assertEquals(1L, stats.get("requestCount"), "an accepted request is counted as one");
        assertEquals(3L, stats.get("rejectedCount"));
    }

    @Test
    void aRejectedGhostRequestIsCountedAsRejectedAndNotAsARequest() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(
            com.hellblazer.luciferase.lucien.forest.ghost.GhostType.FACES);
        var provider = new GhostExchangeServiceImpl.GhostLayerProvider<MortonKey, LongEntityID, String>() {
            @Override public GhostLayer<MortonKey, LongEntityID, String> getGhostLayer(long treeId) { return layer; }
            @Override public int getCurrentRank() { return 0; }
            @Override public void addGhostElement(com.hellblazer.luciferase.lucien.forest.ghost.GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public void updateGhostElement(com.hellblazer.luciferase.lucien.forest.ghost.GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public boolean removeGhostElement(String entityId, long treeId) { return true; }
            @Override public StatsResponse getGlobalStats() { return StatsResponse.getDefaultInstance(); }
        };
        var service = new GhostExchangeServiceImpl<>(provider, SERIALIZER, LongEntityID.class, MAX_RANK);
        shutdown = service::shutdown;
        open(service);
        var stub = GhostExchangeGrpc.newBlockingStub(channel);

        assertThrows(StatusRuntimeException.class, () -> stub.requestGhosts(
            GhostRequest.newBuilder().setRequesterRank(MAX_RANK + 1).build()));
        assertThrows(StatusRuntimeException.class, () -> stub.syncGhosts(
            SyncRequest.newBuilder().setRequesterRank(-1).build()));
        var tooManyTrees = SyncRequest.newBuilder().setRequesterRank(1);
        for (long i = 0; i < 5_000; i++) {
            tooManyTrees.addTreeIds(i);
        }
        assertThrows(StatusRuntimeException.class, () -> stub.syncGhosts(tooManyTrees.build()));
        assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(
            StatsRequest.newBuilder().setRequesterRank(-1).build()));

        var stats = service.getServiceStats();
        assertEquals(0L, stats.get("requestCount"));
        assertEquals(0L, stats.get("syncRequestCount"));
        assertEquals(4L, stats.get("rejectedCount"));
    }

    private void open(io.grpc.BindableService service) throws Exception {
        var name = "rejected-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }
}
