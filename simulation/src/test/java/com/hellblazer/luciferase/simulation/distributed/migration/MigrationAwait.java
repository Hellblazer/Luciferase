/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.migration;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The one place the migration tests wait for a future. The bound is a hang guard, not a performance bound: it is
 * long enough that a stalled CI runner does not fail a correctness test (CLAUDE.md, "Timing-Dependent and Flaky
 * Tests").
 */
final class MigrationAwait {

    /** Seconds a test waits for a migration future before it declares a hang. */
    static final long HANG_GUARD_SECONDS = 60;

    private MigrationAwait() {
    }

    static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(HANG_GUARD_SECONDS, TimeUnit.SECONDS);
    }
}
