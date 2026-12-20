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
package com.hellblazer.luciferase.portal.web.service;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.UUIDEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest.RenderType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bridges a RenderService builds time their work with the clock the service was given (Luciferase-c79fg).
 */
@Timeout(60)
public class RenderServiceClockTest {

    /** A clock that counts how often it is read. */
    public static final class CountingClock implements Clock {
        public final AtomicInteger reads = new AtomicInteger();

        @Override
        public long currentTimeMillis() {
            reads.incrementAndGet();
            return 1_000L;
        }

        @Override
        public long nanoTime() {
            reads.incrementAndGet();
            return 1_000_000_000L;
        }
    }

    public static Tetree<UUIDEntityID, Object> tetree() {
        var tetree = new Tetree<UUIDEntityID, Object>(UUIDEntityID::new, 10, (byte) 10);
        tetree.insert(new Point3f(0.25f, 0.25f, 0.25f), (byte) 10, Map.of());
        tetree.insert(new Point3f(0.75f, 0.75f, 0.75f), (byte) 10, Map.of());
        return tetree;
    }

    public static Octree<UUIDEntityID, Object> octree() {
        var octree = new Octree<UUIDEntityID, Object>(UUIDEntityID::new, 10, (byte) 10);
        octree.insert(new Point3f(0.25f, 0.25f, 0.25f), (byte) 10, Map.of());
        octree.insert(new Point3f(0.75f, 0.75f, 0.75f), (byte) 10, Map.of());
        return octree;
    }

    @Test
    void esvtBuildReadsTheServiceClock() {
        var clock = new CountingClock();
        var service = new RenderService(clock);

        assertNotNull(service.createRender("s", tetree(), new CreateRenderRequest(RenderType.ESVT, 5, 16)));

        assertTrue(clock.reads.get() > 0, "the ESVT bridge read the injected clock");
    }

    @Test
    void esvoBuildReadsTheServiceClock() {
        var clock = new CountingClock();
        var service = new RenderService(clock);

        assertNotNull(service.createRender("s", octree(), new CreateRenderRequest(RenderType.ESVO, 5, 16)));

        assertTrue(clock.reads.get() > 0, "the ESVO bridge read the injected clock");
    }

    @Test
    void rejectsANullClock() {
        assertThrows(NullPointerException.class, () -> new RenderService((Clock) null));
    }
}
