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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.gpu.profiler.GPUPerformanceProfiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The clock setters reject null with the same NullPointerException as the constructors (Luciferase-c79fg).
 */
@Timeout(60)
class NullClockSettersTest {

    @Test
    void memoryAccountantRejectsANullClock() {
        var accountant = new GPUMemoryAccountant(1024L * 1024L);
        assertThrows(NullPointerException.class, () -> accountant.setClock(null));
    }

    @Test
    void performanceProfilerRejectsANullClock() {
        var profiler = new GPUPerformanceProfiler();
        assertThrows(NullPointerException.class, () -> profiler.setClock(null));
    }
}
