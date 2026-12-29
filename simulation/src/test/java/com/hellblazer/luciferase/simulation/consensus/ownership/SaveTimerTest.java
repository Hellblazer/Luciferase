/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

class SaveTimerTest {

    private final TestClock       clock = new TestClock(1_000);
    private final List<SaveTimer> nodes = Stream.of(A, B, C)
                                                .sorted(OwnershipMap.NODE_ORDER)
                                                .map(n -> new SaveTimer(n, new SaveTimes(Duration.ofSeconds(60),
                                                                                         Duration.ofSeconds(10)), clock))
                                                .toList();

    private List<Boolean> due() {
        return nodes.stream().map(n -> n.due(Set.of(A, B, C))).toList();
    }

    @Test
    void theNextNodeAsksIfTheFirstDoesNot() {
        clock.advance(59_999);
        assertEquals(List.of(false, false, false), due());
        clock.advance(1);
        assertEquals(List.of(true, false, false), due());
        clock.advance(10_000);
        assertEquals(List.of(true, true, false), due());
        clock.advance(10_000);
        assertEquals(List.of(true, true, true), due());
    }

    @Test
    void aMarkBeginsTheIntervalAgain() {
        clock.advance(80_000);
        nodes.forEach(SaveTimer::begin);
        assertEquals(List.of(false, false, false), due());
        clock.advance(60_000);
        assertEquals(List.of(true, false, false), due());
    }

    @Test
    void aNodeOutsideTheViewAsksForNothingAndHoldsNobodyUp() {
        var last = Stream.of(A, B, C).max(OwnershipMap.NODE_ORDER).orElseThrow();
        clock.advance(60_000);
        assertTrue(nodes.getLast().due(Set.of(last)));
        assertFalse(nodes.getFirst().due(Set.of(last)));
    }
}
