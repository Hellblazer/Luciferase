/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.animals.StopFile.Now;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StopFileTest {

    private final TestClock clock = new TestClock(1_000_000);
    @TempDir
    private       Path      node;

    private void touch() throws IOException {
        Files.writeString(node.resolve(StopFile.STOP), "");
    }

    private void remove() throws IOException {
        Files.delete(node.resolve(StopFile.STOP));
    }

    @Test
    void theStopIsAskedForOnceAndEndsWithTheFile() throws IOException {
        var file = new StopFile(node, clock);
        assertEquals(Now.NOTHING, file.look(false));
        touch();
        assertEquals(Now.STAND_STILL, file.look(false));
        assertEquals(Now.NOTHING, file.look(false));
        assertEquals(Now.NOTHING, file.look(true));
        remove();
        assertEquals(Now.GO_ON, file.look(true));
        assertEquals(Now.NOTHING, file.look(true), "the log has not taken it in yet");
        assertEquals(Now.NOTHING, file.look(false));
        touch();
        assertEquals(Now.STAND_STILL, file.look(false));
    }

    @Test
    void aNodeWithoutTheFileLeavesTheWorldStanding() throws IOException {
        assertEquals(Now.NOTHING, new StopFile(node, clock).look(true));
    }

    /** Neither a start with the file nor one after it was taken away changes what the operator wants. */
    @Test
    void aNodeThatStartsAgainKeepsToTheFile() throws IOException {
        touch();
        assertEquals(Now.STAND_STILL, new StopFile(node, clock).look(false));
        assertEquals(Now.NOTHING, new StopFile(node, clock).look(true));
        assertEquals(Now.STAND_STILL, new StopFile(node, clock).look(false), "the first may not have come to the log");
        remove();
        assertEquals(Now.GO_ON, new StopFile(node, clock).look(true));
        assertEquals(Now.NOTHING, new StopFile(node, clock).look(true));
    }

    @Test
    void aLogThatDoesNotTakeTheStopInIsNamed() throws IOException {
        var file = new StopFile(node, clock);
        touch();
        assertEquals(Now.STAND_STILL, file.look(false));
        clock.advance(StopFile.PATIENCE.toMillis());
        assertEquals(Now.NOTHING, file.look(false));
        clock.advance(1);
        assertEquals(Now.COMPLAIN, file.look(false));
        assertEquals(Now.NOTHING, file.look(false));
        clock.advance(StopFile.PATIENCE.toMillis() + 1);
        assertEquals(Now.COMPLAIN, file.look(false));
        assertEquals(Now.NOTHING, file.look(true));
        // another node has set the world going again
        clock.advance(StopFile.PATIENCE.toMillis() + 1);
        assertEquals(Now.NOTHING, file.look(false));
    }
}
