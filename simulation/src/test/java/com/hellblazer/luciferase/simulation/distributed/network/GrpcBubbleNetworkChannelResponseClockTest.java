/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.BubbleMigrationServiceGrpc;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.EntityDepartureEvent;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckRequest;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The channel stamps its health-check response and its migration response (initiateMigration) with the injected
 * clock's wall-clock milliseconds, the unit a remote reader can compare; a monotonic nanosecond reading has no
 * meaning on another host (Luciferase-c79fg).
 */
@Timeout(60)
class GrpcBubbleNetworkChannelResponseClockTest {

    @Test
    void migrationResponseCarriesTheClockMilliseconds() throws Exception {
        var clock = new TestClock(1_700_000_000_123L);
        var server = new GrpcBubbleNetworkChannel(true);
        server.setClock(clock);
        server.initialize(UUID.randomUUID(), "localhost:0");
        var channel = Grpc.newChannelBuilder(server.getLocalAddress(), InsecureChannelCredentials.create()).build();
        try {
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(channel);
            var event = EntityDepartureEvent.newBuilder()
                                            .setVersion(1)
                                            .setEntityId("entity-1")
                                            .setSourceBubbleId(UUID.randomUUID().toString())
                                            .setTargetBubbleId(UUID.randomUUID().toString())
                                            .build();

            var response = stub.initiateMigration(event);

            assertEquals(1_700_000_000_123L, response.getResponseTimestamp());
        } finally {
            assertTrue(channel.shutdownNow().awaitTermination(60, TimeUnit.SECONDS), "timed out");
            server.close();
        }
    }

    @Test
    void healthCheckResponseCarriesTheClockMilliseconds() throws Exception {
        var clock = new TestClock(1_700_000_000_000L);
        var server = new GrpcBubbleNetworkChannel(true);
        server.setClock(clock);
        server.initialize(UUID.randomUUID(), "localhost:0");
        var channel = Grpc.newChannelBuilder(server.getLocalAddress(), InsecureChannelCredentials.create()).build();
        try {
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(channel);

            var response = stub.healthCheck(HealthCheckRequest.newBuilder().setVersion(1).build());

            assertEquals(1_700_000_000_000L, response.getResponseTimestamp());
        } finally {
            assertTrue(channel.shutdownNow().awaitTermination(60, TimeUnit.SECONDS), "timed out");
            server.close();
        }
    }

    /** A clock without nanoTime would only fail later, when the first channel to a peer is built with it. */
    @Test
    void aClockThatCannotTimeAChannelIsRefusedAndTheOldOneStays() throws Exception {
        var clock = new TestClock(1_700_000_000_000L);
        var server = new GrpcBubbleNetworkChannel(true);
        server.setClock(clock);

        assertThrows(IllegalArgumentException.class, () -> server.setClock(Clock.fixed(5)));

        server.initialize(UUID.randomUUID(), "localhost:0");
        var channel = Grpc.newChannelBuilder(server.getLocalAddress(), InsecureChannelCredentials.create()).build();
        try {
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(channel);

            var response = stub.healthCheck(HealthCheckRequest.newBuilder().setVersion(1).build());

            assertEquals(1_700_000_000_000L, response.getResponseTimestamp());
        } finally {
            channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
            server.close();
        }
    }
}
