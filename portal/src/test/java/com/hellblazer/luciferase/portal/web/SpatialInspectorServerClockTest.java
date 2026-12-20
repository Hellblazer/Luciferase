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
package com.hellblazer.luciferase.portal.web;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest.RenderType;
import com.hellblazer.luciferase.portal.web.service.RenderServiceClockTest;
import com.hellblazer.luciferase.portal.web.service.RenderServiceClockTest.CountingClock;
import io.javalin.testtools.JavalinTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server stamps its responses with the injected clock and hands the same clock to its render service
 * (Luciferase-c79fg).
 */
@Timeout(60)
class SpatialInspectorServerClockTest {

    private static final long EPOCH_MS = 1_700_000_000_000L;

    @Test
    void healthTimestampIsTheInjectedClockTime() {
        var server = new SpatialInspectorServer(0, new TestClock(EPOCH_MS));
        JavalinTest.test(server.app(), (javalin, client) -> {
            var body = client.get("/api/health").body().string();
            assertTrue(body.contains("\"timestamp\":\"" + Instant.ofEpochMilli(EPOCH_MS) + "\""), body);
        });
    }

    @Test
    void errorTimestampIsTheInjectedClockTime() {
        var server = new SpatialInspectorServer(0, new TestClock(EPOCH_MS));
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/api/spatial/info");
            assertEquals(400, response.code());
            assertTrue(response.body().string().contains("\"timestamp\":\"" + Instant.ofEpochMilli(EPOCH_MS) + "\""));
        });
    }

    @Test
    void sessionClockMethodsRejectANullClock() {
        var session = SpatialSession.create(new TestClock(EPOCH_MS));
        assertThrows(NullPointerException.class, () -> SpatialSession.create(null));
        assertThrows(NullPointerException.class, () -> session.touch(null));
        assertThrows(NullPointerException.class, () -> session.isExpired(1_000L, (Clock) null));
    }

    @Test
    void sessionExpiryReadsTheSuppliedClock() {
        var clock = new TestClock(EPOCH_MS);
        var session = SpatialSession.create(clock);

        assertFalse(session.isExpired(1_000L, clock));
        clock.advance(1_001L);
        assertTrue(session.isExpired(1_000L, clock));
    }

    @Test
    void renderServiceBuildsReadTheServerClock() {
        var clock = new CountingClock();
        var server = new SpatialInspectorServer(0, clock);
        var before = clock.reads.get();

        server.renderService().createRender("s", RenderServiceClockTest.tetree(),
                                            new CreateRenderRequest(RenderType.ESVT, 5, 16));

        assertTrue(clock.reads.get() > before, "the render service's bridge read the server's clock");
    }
}
