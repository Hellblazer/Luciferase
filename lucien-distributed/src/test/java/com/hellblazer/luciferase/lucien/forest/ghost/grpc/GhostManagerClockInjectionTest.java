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
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A clock given to a {@link GhostCommunicationManager} reaches the service that answers its peers
 * (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GhostManagerClockInjectionTest {

    private final SimpleServiceDiscovery discovery = new SimpleServiceDiscovery("localhost", 0);

    private GhostCommunicationManager<MortonKey, LongEntityID, String> serving;
    private GhostCommunicationManager<MortonKey, LongEntityID, String> asking;

    private GhostCommunicationManager<MortonKey, LongEntityID, String> manager(int rank) throws IOException {
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
        rank, "localhost", 0, ContentSerializer.STRING_SERIALIZER, LongEntityID.class, discovery,
        GrpcCredentialFactory.ServerAuth.insecure(), GrpcCredentialFactory.insecureChannel());
        manager.start();
        return manager;
    }

    @AfterEach
    void shutdown() {
        if (asking != null) {
            asking.shutdown();
        }
        if (serving != null) {
            serving.shutdown();
        }
    }

    @Test
    void ghostBatchesAreStampedByTheManagersClock() throws IOException {
        serving = manager(0);
        asking = manager(1);
        serving.setClock(new TestClock(5_000_250));
        serving.addGhostLayer(1L, new GhostLayer<>(GhostType.FACES));

        var batch = asking.requestGhosts(0, 1L, GhostType.FACES, null);

        assertNotNull(batch);
        assertEquals(5_000L, batch.getTimestamp().getSeconds());
        assertEquals(250_000_000, batch.getTimestamp().getNanos());
    }

    /** The client refuses a clock that cannot time its channels; the service must not have taken it by then. */
    @Test
    void aRefusedClockReachesNeitherTheServiceNorTheClient() throws IOException {
        serving = manager(0);
        asking = manager(1);
        serving.setClock(new TestClock(5_000_250));
        serving.addGhostLayer(1L, new GhostLayer<>(GhostType.FACES));

        assertThrows(IllegalArgumentException.class, () -> serving.setClock(Clock.fixed(9_000_000)));

        var batch = asking.requestGhosts(0, 1L, GhostType.FACES, null);
        assertNotNull(batch);
        assertEquals(5_000L, batch.getTimestamp().getSeconds());
    }
}
