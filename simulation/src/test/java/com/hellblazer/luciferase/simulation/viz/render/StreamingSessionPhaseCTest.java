/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.simulation.viz.render.protocol.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import javax.vecmath.Point3f;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class StreamingSessionPhaseCTest {

    // W7: track builder for cleanup to prevent daemon thread pool leak across tests
    private RegionBuilder currentBuilder;

    @AfterEach
    void closeBuilder() {
        if (currentBuilder != null) {
            currentBuilder.close();
        }
    }

    @Test
    void helloAckSentOnHello() throws InterruptedException {
        var fixture = makeFixture();
        fixture.client.sendToServer(new ClientMessage.Hello("1.0"));
        fixture.session.processNext(200, TimeUnit.MILLISECONDS);
        var ack = fixture.client.nextServerMessage(200, TimeUnit.MILLISECONDS);
        assertInstanceOf(ServerMessage.HelloAck.class, ack);
    }

    @Test
    void snapshotManifestSentForOccupiedKeys() throws InterruptedException {
        var facade = WorldFixture.octree(4, 8)
            .withEntity(1L, 100, 100, 100)
            .withEntity(2L, 5000, 5000, 5000)
            .build();
        var fixture = makeFixtureWithWorld(facade);

        fixture.client.sendToServer(new ClientMessage.Hello("1.0"));
        fixture.session.processNext(200, TimeUnit.MILLISECONDS);
        fixture.client.nextServerMessage(200, TimeUnit.MILLISECONDS); // discard HelloAck

        fixture.client.sendToServer(new ClientMessage.SnapshotRequest("req-1", 4));
        fixture.session.processNext(200, TimeUnit.MILLISECONDS);

        var manifest = fixture.client.nextServerMessage(500, TimeUnit.MILLISECONDS);
        assertInstanceOf(ServerMessage.SnapshotManifest.class, manifest);
        var m = (ServerMessage.SnapshotManifest) manifest;
        assertEquals("req-1", m.requestId());
        assertFalse(m.regions().isEmpty(), "manifest must contain occupied regions");
    }

    @Test
    void emptyWorldSnapshotManifestHasNoRegions() throws InterruptedException {
        // W5: verify SnapshotRequest against empty world produces empty regions list
        var fixture = makeFixture(); // empty world (no entities)
        fixture.client.sendToServer(new ClientMessage.Hello("1.0"));
        fixture.session.processNext(200, TimeUnit.MILLISECONDS);
        fixture.client.nextServerMessage(200, TimeUnit.MILLISECONDS); // discard HelloAck

        fixture.client.sendToServer(new ClientMessage.SnapshotRequest("req-empty", 4));
        fixture.session.processNext(200, TimeUnit.MILLISECONDS);

        var manifest = fixture.client.nextServerMessage(500, TimeUnit.MILLISECONDS);
        assertInstanceOf(ServerMessage.SnapshotManifest.class, manifest);
        var m = (ServerMessage.SnapshotManifest) manifest;
        assertEquals("req-empty", m.requestId());
        assertTrue(m.regions().isEmpty(), "empty world must produce empty manifest");
    }

    /** A key above the frame's level cap is left out of the manifest, which lists only what can be sent. */
    @Test
    void snapshotLeavesOutKeysTheFrameCannotCarry() throws InterruptedException {
        var fixture = makeFixtureWithWorld(new FixedKeyWorld(FixedKeyWorld.UNCARRIABLE, FixedKeyWorld.CARRIABLE));

        fixture.client.sendToServer(new ClientMessage.SnapshotRequest("req-cap", 4));
        fixture.session.processNext(10, TimeUnit.SECONDS);

        var manifest = (ServerMessage.SnapshotManifest) fixture.client.nextServerMessage(10, TimeUnit.SECONDS);
        assertEquals(java.util.List.of(FixedKeyWorld.CARRIABLE),
                     manifest.regions().stream().map(ServerMessage.SnapshotManifest.RegionEntry::key).toList());
    }

    // --- helpers ---
    record Fixture(StreamingSession session, InProcessTransport.ClientView client) {}

    Fixture makeFixture() {
        var facade = WorldFixture.octree(4, 8).build();
        return makeFixtureWithWorld(facade);
    }

    Fixture makeFixtureWithWorld(SpatialIndexFacade facade) {
        var transport = new InProcessTransport();
        var tracker = new DirtyTracker();
        var cache = new StreamingCache();
        currentBuilder = new RegionBuilder(1, 10, 8, 64);
        var buildQueue = new BuildQueue(facade, tracker, currentBuilder,
            (k, v, d) -> cache.put(k, v, d));
        var subscriptions = new SubscriptionManager();
        var session = new StreamingSession(
            "sess-test", transport.serverTransport(),
            facade, tracker, cache, buildQueue, subscriptions);
        return new Fixture(session, transport.clientView());
    }
}
