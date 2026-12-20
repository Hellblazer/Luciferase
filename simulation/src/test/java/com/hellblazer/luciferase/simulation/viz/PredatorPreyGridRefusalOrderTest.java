/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): refusals under reordering. An id held by two bubbles (the state of
 * Luciferase-onv6v; {@link PredatorPreyGridDuplicateIdTest} makes one the same way) has two decisions per tick, and a
 * move into a bubble that holds the id is refused or accepted. This runs the same seeded simulation, with 12 ids each
 * held by all six leaves from the first tick (so moves of them are refused), in grid order and with the entities and the leaves visited in reverse order, and
 * compares per-tick digests of every record (a duplicate is two records, not one) and the accountant's totals and
 * per-leaf counts.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridRefusalOrderTest {

    /** Entities move between leaves within 150 ticks, topology never runs, as in the duplicate-id test. */
    private static final PredatorPreyGridSimulation.Config NO_TOPOLOGY =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 20, 6, 40, 16, 1_000_000, 20, 1, 40);
    private static final int TICKS = 150;

    private record Run(List<String> digests, int duplicatesAtEnd, long refusals) {}

    /**
     * Copies the 12 entities with the smallest ids into every other leaf before the first tick, so each of them is held
     * by all six leaves and a move of the registered one into any leaf is refused.
     */
    private static void plantDuplicates(PredatorPreyGridSimulation sim) {
        var leaves = new ArrayList<>(sim.grid().getBubblesWithKeys().entrySet());
        leaves.sort(Comparator.comparing(e -> e.getKey().toString()));
        var all = new TreeMap<String, EnhancedBubble.EntityRecord>();
        var ownerOf = new TreeMap<String, EnhancedBubble>();
        for (var leaf : leaves) {
            for (var r : leaf.getValue().getAllEntityRecords()) {
                all.put(r.id(), r);
                ownerOf.put(r.id(), leaf.getValue());
            }
        }
        int planted = 0;
        for (var entry : all.entrySet()) {
            if (planted++ == 12) {
                break;
            }
            for (var leaf : leaves) {
                if (leaf.getValue() != ownerOf.get(entry.getKey())) {
                    leaf.getValue().putRecord(entry.getValue());
                }
            }
        }
    }

    private static Run run(Consumer<PredatorPreyGridSimulation> setup) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY)) {
            plantDuplicates(sim);
            setup.accept(sim);
            var digests = new ArrayList<String>();
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                digests.add(digest(sim));
            }
            int holders = 0;
            var seen = new TreeSet<String>();
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var id : bubble.getEntities()) {
                    if (!seen.add(id)) {
                        holders++;
                    }
                }
            }
            long refusals = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR
                                                              && e.getFormattedMessage().contains("it already holds that id")).count();
            return new Run(digests, holders, refusals);
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** Every record (not keyed by id), the accountant's total and its count per leaf, as one digest. */
    private static String digest(PredatorPreyGridSimulation sim) {
        var lines = new TreeSet<String>();
        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
            for (var r : entry.getValue().getAllEntityRecords()) {
                var p = r.position();
                var v = r.velocity();
                lines.add(entry.getKey() + " " + r.id() + " " + Float.floatToRawIntBits(p.x) + " " + Float.floatToRawIntBits(p.y) + " "
                          + Float.floatToRawIntBits(p.z) + " " + Float.floatToRawIntBits(v.x) + " " + Float.floatToRawIntBits(v.y)
                          + " " + Float.floatToRawIntBits(v.z));
            }
        }
        var counts = new TreeMap<String, Integer>();
        sim.accountant().getDistribution().forEach((bubble, n) -> counts.put(String.valueOf(sim.grid().getKeyForBubble(bubble)), n));
        var probe = sim.probe();
        try {
            var md = MessageDigest.getInstance("SHA-256");
            md.update(("total=" + probe.accountantTotal() + " bubbleSide=" + probe.bubbleSideTotal() + " distinct=" + probe.distinctIds()
                       + " valid=" + probe.accountantValid() + " counts=" + counts + "\n").getBytes(StandardCharsets.UTF_8));
            for (var line : lines) {
                md.update((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aDuplicateIdGivesTheSameTrajectoryAndAccountantTotalsInAnyVisitOrder() {
        var grid = run(sim -> { });
        assertTrue(grid.duplicatesAtEnd() > 0, "the run still holds the duplicate at the end, or it shows nothing about refusals");
        assertTrue(grid.refusals() > 0, "a move into the leaf that holds the other copy was refused at least once, or the test shows nothing");

        Comparator<EnhancedBubble.EntityRecord> byId = Comparator.comparing(EnhancedBubble.EntityRecord::id);
        var reversedEntities = run(sim -> sim.setEntityOrder(byId.reversed()));
        var reversedBoth = run(sim -> {
            sim.setEntityOrder(byId.reversed());
            sim.setVisitOrder(Comparator.comparing(EnhancedBubble::id).reversed());
        });

        for (var other : List.of(reversedEntities, reversedBoth)) {
            int first = -1;
            for (int i = 0; i < TICKS && first < 0; i++) {
                if (!grid.digests().get(i).equals(other.digests().get(i))) {
                    first = i;
                }
            }
            assertEquals(-1, first, "the run with a duplicate id first differs from grid order at tick " + (first + 1)
                                    + " (digest of every record, the accountant total and its per-leaf counts)");
        }
    }
}
