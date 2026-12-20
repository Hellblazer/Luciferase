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

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The GPU service times renders with the clock it is given and rejects a null one (Luciferase-c79fg). A render needs
 * an OpenCL device, so these tests read the clock the service holds.
 */
@Timeout(60)
class GpuServiceClockTest {

    @Test
    void constructorTakesTheClock() {
        var clock = new TestClock(1_700_000_000_000L);
        assertSame(clock, new GpuService(clock).getClock());
    }

    @Test
    void setClockReplacesTheClock() {
        var service = new GpuService();
        var clock = new TestClock(1_700_000_000_000L);
        service.setClock(clock);
        assertSame(clock, service.getClock());
    }

    @Test
    void constructorAndSetterRejectANullClock() {
        assertThrows(NullPointerException.class, () -> new GpuService(null));
        assertThrows(NullPointerException.class, () -> new GpuService().setClock(null));
    }
}
