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
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostAck;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRemoval;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostUpdate;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostExchangeServiceImpl;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flood of messages on one stream of each service never has two handlers in flight, and the ghost stream keeps the
 * order of its messages (Luciferase-06ujn). The handlers are the services' own; the provider behind each counts how
 * many callers are inside it at once.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class StreamFlowControlTest {

    private static final int FLOOD = 300;

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    private final AtomicInteger inside    = new AtomicInteger();
    private final AtomicInteger highWater = new AtomicInteger();
    private final List<String>  order     = Collections.synchronizedList(new ArrayList<>());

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
    void aFloodOnAGhostStreamRunsOneHandlerAtATimeAndInOrder() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(
            com.hellblazer.luciferase.lucien.forest.ghost.GhostType.FACES);
        var provider = new GhostExchangeServiceImpl.GhostLayerProvider<MortonKey, LongEntityID, String>() {
            @Override public GhostLayer<MortonKey, LongEntityID, String> getGhostLayer(long treeId) { return layer; }
            @Override public int getCurrentRank() { return 0; }
            @Override public void addGhostElement(com.hellblazer.luciferase.lucien.forest.ghost.GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public void updateGhostElement(com.hellblazer.luciferase.lucien.forest.ghost.GhostElement<MortonKey, LongEntityID, String> e) { }
            @Override public boolean removeGhostElement(String entityId, long treeId) {
                enter();
                order.add(entityId);
                leave();
                return true;
            }
            @Override public StatsResponse getGlobalStats() { return StatsResponse.getDefaultInstance(); }
        };
        var service = new GhostExchangeServiceImpl<>(provider, SERIALIZER, LongEntityID.class, 10);
        shutdown = service::shutdown;
        open(service);

        var acks = new CountDownLatch(FLOOD);
        var requests = GhostExchangeGrpc.newStub(channel).streamGhostUpdates(new StreamObserver<GhostAck>() {
            @Override public void onNext(GhostAck ack) { acks.countDown(); }
            @Override public void onError(Throwable t) { }
            @Override public void onCompleted() { }
        });
        var expected = new ArrayList<String>();
        for (int i = 0; i < FLOOD; i++) {
            expected.add(Integer.toString(i));
            requests.onNext(GhostUpdate.newBuilder().setRemove(GhostRemoval.newBuilder().setEntityId(Integer.toString(i))
                                                                          .setSourceTreeId(1L)).build());
        }
        assertTrue(acks.await(30, TimeUnit.SECONDS), "every message is acknowledged");
        requests.onCompleted();
        assertEquals(1, highWater.get(), "never two handlers of one stream at once");
        assertEquals(expected, order, "in the order the client sent them");
    }

    @Test
    void aFloodOnABalanceStreamRunsOneHandlerAtATime() throws Exception {
        var provider = new BalanceServerSecurityTest.StubProvider() {
            @Override public BalanceStatistics getStatistics() {
                enter();
                leave();
                return BalanceStatistics.getDefaultInstance();
            }
        };
        var service = new BalanceCoordinatorServer(provider);
        shutdown = service::shutdown;
        open(service);

        var echoes = new CountDownLatch(FLOOD);
        var requests = BalanceCoordinatorGrpc.newStub(channel).streamBalanceUpdates(new StreamObserver<BalanceStatistics>() {
            @Override public void onNext(BalanceStatistics stats) { echoes.countDown(); }
            @Override public void onError(Throwable t) { }
            @Override public void onCompleted() { }
        });
        for (int i = 0; i < FLOOD; i++) {
            requests.onNext(BalanceStatistics.newBuilder().setTotalRoundsCompleted(i).build());
        }
        assertTrue(echoes.await(30, TimeUnit.SECONDS), "every message is answered");
        requests.onCompleted();
        assertEquals(1, highWater.get(), "never two handlers of one stream at once");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private void enter() {
        highWater.accumulateAndGet(inside.incrementAndGet(), Math::max);
        Thread.yield();     // widen the window in which an overlapping handler would be seen
    }

    private void leave() {
        inside.decrementAndGet();
    }

    private void open(io.grpc.BindableService service) throws Exception {
        var name = "stream-flow-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
    }
}
