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
import com.hellblazer.luciferase.simulation.animals.AnimalRecords.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimalRecordsTest {

    private final TestClock clock = new TestClock(1_000_000);
    @TempDir
    private       Path      world;

    /** Two nodes: a, b and c are born on the first, and d on the second. */
    @BeforeEach
    void begin() throws IOException {
        for (int i = 0; i < 2; i++) {
            Files.createDirectories(AnimalPlan.node(world, i));
        }
        write(0, "born a", "born b", "born c");
        write(1, "born d");
        clock.advance(60_000);
    }

    /** One start of a node. */
    private void write(int node, String... notes) throws IOException {
        try (var records = new AnimalRecords(AnimalPlan.node(world, node), clock)) {
            for (var note : notes) {
                records.note(note.split(" ")[0], note.split(" ")[1]);
            }
        }
    }

    private void held(int node, String... ids) throws IOException {
        Files.write(AnimalPlan.node(world, node).resolve("held.txt"), List.of(ids));
    }

    private Outcome check(Integer... absent) throws IOException {
        return AnimalRecords.check(world, 2, Set.of(absent), Set.of());
    }

    @Test
    void allAreThereOnceOrAreDead() throws IOException {
        write(1, "eaten a", "starved b");
        held(0, "d");
        held(1, "c");
        var outcome = check();
        assertEquals(new Outcome(4, 1, 1, 2, Set.of(), Set.of(), Set.of()), outcome);
        assertTrue(outcome.sound());
    }

    @Test
    void theLostTheReturnedAndTheDoubledAreFound() throws IOException {
        write(1, "eaten a");
        held(0, "a", "c");
        held(1, "c", "d");
        var outcome = check();
        assertEquals(new Outcome(4, 1, 0, 3, Set.of("b"), Set.of("a"), Set.of("c")), outcome);
        assertFalse(outcome.sound());
    }

    @Test
    void oneThatNobodyHasSeenBornIsWrongToo() throws IOException {
        held(0, "a", "b", "c", "x");
        held(1, "d");
        assertEquals(Set.of("x"), check().returned());
    }

    /** The backup the others go on from is older than the node's last notes. */
    @Test
    void whatADeadNodeDidLastMayBeUndone() throws IOException {
        write(1, "eaten a", "starved b", "born e");
        held(0, "a", "c", "d");
        assertTrue(check(1).sound(), () -> "a, b and e are the dead node's last");
        held(1);
        assertFalse(check().sound(), "no node has died");
    }

    /** A machine that is gone can have taken its records with it. */
    @Test
    void withoutTheRecordsOfADeadNodeNothingIsSaid() throws IOException {
        held(0, "a", "b", "c", "d");
        Files.delete(AnimalPlan.node(world, 1).resolve("records-0.txt"));
        assertThrows(IOException.class, () -> check(1));
    }

    @Test
    void whatAnEarlierStartHeldIsForgotten() throws IOException {
        held(0, "a", "b", "c");
        held(1, "d");
        assertTrue(check().sound());
        write(1);
        assertThrows(IOException.class, this::check);
    }

    @Test
    void thoseOfTheSaveCountAsBorn() throws IOException {
        write(1, "eaten s2");
        held(0, "a", "b", "c", "s1");
        held(1, "d");
        assertTrue(AnimalRecords.check(world, 2, Set.of(), Set.of("s1", "s2")).sound());
        assertEquals(Set.of("s3"), AnimalRecords.check(world, 2, Set.of(), Set.of("s1", "s2", "s3")).missing());
    }

    @Test
    void whatWasHeldBeforeTheWorldWentOnIsForgotten() throws IOException {
        try (var records = new AnimalRecords(AnimalPlan.node(world, 0), clock)) {
            records.held(Set.of("a", "b", "c"));
            held(1, "d");
            assertTrue(check().sound());
            records.moving();
            assertThrows(IOException.class, this::check);
        }
    }

    @Test
    void aFailureOfManyLinesIsOneNote() throws IOException {
        try (var records = new AnimalRecords(AnimalPlan.node(world, 1), clock)) {
            records.note("failed", "it broke\nDetail: one two\r\n\tat somewhere in it");
        }
        write(1);
        held(0, "a", "b", "c");
        held(1, "d");
        assertTrue(check().sound());
    }

    @Test
    void onlyANodeThatTheOthersHaveSeenIsBack() throws IOException {
        var node = AnimalPlan.node(world, 0);
        try (var records = new AnimalRecords(node, clock)) {
            assertFalse(AnimalRecords.again(node), "it never got as far as the group");
            records.joined();
            assertThrows(IllegalStateException.class, () -> AnimalRecords.again(node),
                         "the animals it had not made would be lost");
            records.peopled();
            assertTrue(AnimalRecords.again(node));
        }
        try (var records = new AnimalRecords(node, clock)) {
            assertTrue(AnimalRecords.again(node));
        }
    }

    @Test
    void anEmptyWorldAndANodeThatHasNotSaidWhatItHoldsAreNotSound() throws IOException {
        assertThrows(IOException.class, this::check);
        write(1, "eaten a", "eaten b", "eaten c", "eaten d");
        held(0);
        held(1);
        assertFalse(check().sound());
    }
}
