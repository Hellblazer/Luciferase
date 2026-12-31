/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node that waits for a step of its start that may never come says meanwhile what CHOAM says of it.
 *
 * @author hal.hildebrand
 */
class MemberReportsTest {

    private final AtomicReference<Optional<ULong>> behind = new AtomicReference<>(Optional.empty());
    private final AtomicReference<OptionalInt>     halted = new AtomicReference<>(OptionalInt.empty());
    private final List<String>                     noted  = new ArrayList<>();
    private final MemberReports                    reports = new MemberReports(behind::get, halted::get,
                                                                              (what, more) -> noted.add(what + " " + more));

    @Test
    void eachChangeIsNotedOnce() {
        reports.look();
        assertEquals(List.of(), noted, "nothing to say at first");
        behind.set(Optional.of(ULong.valueOf(7)));
        reports.look();
        reports.look();
        halted.set(OptionalInt.of(2));
        reports.look();
        behind.set(Optional.empty());
        reports.look();
        assertEquals(List.of("behindTheStores 7", "halted 2", "behindTheStores null"), noted);
    }

    @Test
    void aWaitLooksEachTimeItAsks() {
        var there = new AtomicBoolean();
        var waited = reports.watching(there::get);
        assertFalse(waited.getAsBoolean());
        behind.set(Optional.of(ULong.valueOf(3)));
        assertFalse(waited.getAsBoolean());
        assertEquals(List.of("behindTheStores 3"), noted, "said while the step is still awaited");
        there.set(true);
        assertTrue(waited.getAsBoolean());
    }
}
