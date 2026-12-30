/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.luciferase.common.time.Clock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * The file {@value #STOP} in a node's directory, by which an operator has the whole world stopped, and set going again by
 * taking it away.
 * <p>
 * The log keeps the world standing, also when this node starts again. That the node has asked for the stop is kept in a file
 * beside it, so that it can end the stop after a start too, and so that the nodes without the file don't.
 */
final class StopFile {

    /** What the node is to do now. */
    enum Now {
        NOTHING, STAND_STILL, GO_ON,
        /** To say that the log has not taken the stop in for {@link #PATIENCE}: it may have lost its majority. */
        COMPLAIN
    }

    static final String   STOP     = "stop";
    static final String   ASKED    = "stopping";
    static final Duration PATIENCE = Duration.ofSeconds(30);

    private final Path    directory;
    private final Clock   clock;
    /** This process has seen the file. */
    private       boolean seen;
    /** Since when the log has not taken in the stop that this process asked for, or null. */
    private       Long    waits;

    StopFile(Path directory, Clock clock) {
        this.directory = Objects.requireNonNull(directory, "directory");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** @param stands whether the world stands still, by the log */
    Now look(boolean stands) throws IOException {
        var asked = directory.resolve(ASKED);
        if (!Files.exists(directory.resolve(STOP))) {
            seen = false;
            waits = null;
            return Files.deleteIfExists(asked) ? Now.GO_ON : Now.NOTHING;
        }
        if (!seen) {
            seen = true;
            Files.writeString(asked, "");
            waits = stands ? null : clock.nanoTime();
            return stands ? Now.NOTHING : Now.STAND_STILL;
        }
        if (stands) {
            waits = null;
        } else if (waits != null && clock.nanoTime() - waits > PATIENCE.toNanos()) {
            waits = clock.nanoTime();
            return Now.COMPLAIN;
        }
        return Now.NOTHING;
    }
}
