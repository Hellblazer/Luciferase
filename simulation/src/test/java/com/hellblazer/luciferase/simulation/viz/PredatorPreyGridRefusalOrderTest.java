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
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): refusals under reordering. An id held by two bubbles (the state of
 * Luciferase-onv6v; {@link PredatorPreyGridDuplicateIdTest} makes one the same way) has two decisions per tick, and a
 * move into a bubble that holds the id is refused or accepted. Each test runs the same seeded simulation, with some ids
 * planted in several leaves from the first tick, under three orders: grid order, the entities of each leaf visited in
 * reverse id order, and both the entities and the leaves in reverse order. It compares per-tick digests of every record
 * (a duplicate is two records, not one) and the accountant's totals and per-leaf counts.
 * <ul>
 *   <li>With every id in all six leaves, every move of a planted id is refused in any order, so the orders cannot
 *       differ in which move is refused.</li>
 *   <li>With each id in two or three leaves, a copy can leave its leaf and a later move into that leaf can be
 *       accepted or refused, depending on which decision was applied first; that is the case the orders can tell
 *       apart.</li>
 * </ul>
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridRefusalOrderTest {

    /** Entities move between leaves within 150 ticks, topology never runs, as in the duplicate-id test. */
    private static final PredatorPreyGridSimulation.Config NO_TOPOLOGY =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 0.05f, 20, 6, 40, 16, 1_000_000, 20, 1);
    private static final int TICKS = 150;
    private static final int PLANTED_TWO_OR_THREE = 60;

    /**
     * How many ids are planted (the ones with the smallest ids) and how many leaves hold each in all, the registered
     * owner included, as a function of the id's rank among them.
     */
    private record Holders(int ids, java.util.function.IntUnaryOperator of) {}

    private static final Holders ALL_SIX = new Holders(12, rank -> 6);
    private static final Holders TWO_OR_THREE = new Holders(PLANTED_TWO_OR_THREE, rank -> 2 + rank % 2);

    private record Run(List<String> digests, int duplicatesAtEnd, long refusals, int plantedIdsWhoseHoldersChanged) {}

    /**
     * Copies the entities with the smallest ids into other leaves before the first tick. {@code holders} says how
     * many leaves hold each one in all: six puts a copy in every other leaf, so a move of the registered one into any
     * leaf is refused; two or three puts copies in the next leaves, in sorted order after the owner's, so a move can
     * go into a leaf that holds a copy (refused) or into one that does not (accepted, leaving a copy behind).
     *
     * @return the planted ids, in order
     */
    private static List<String> plantDuplicates(PredatorPreyGridSimulation sim, Holders holders) {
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
        var plantedIds = new ArrayList<String>();
        for (var entry : all.entrySet()) {
            int rank = plantedIds.size();
            if (rank == holders.ids()) {
                break;
            }
            plantedIds.add(entry.getKey());
            int ownerIndex = 0;
            for (int i = 0; i < leaves.size(); i++) {
                if (leaves.get(i).getValue() == ownerOf.get(entry.getKey())) {
                    ownerIndex = i;
                }
            }
            for (int copy = 1; copy < holders.of().applyAsInt(rank); copy++) {
                leaves.get((ownerIndex + copy) % leaves.size()).getValue().putRecord(entry.getValue());
            }
        }
        return plantedIds;
    }

    /** For each id, the sorted leaf keys that hold it. */
    private static Map<String, Set<String>> holdersOf(PredatorPreyGridSimulation sim, Collection<String> ids) {
        var held = new TreeMap<String, Set<String>>();
        for (var id : ids) {
            held.put(id, new TreeSet<>());
        }
        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
            for (var id : entry.getValue().getEntities()) {
                if (held.containsKey(id)) {
                    held.get(id).add(entry.getKey().toString());
                }
            }
        }
        return held;
    }

    private static Run run(Holders holders, Consumer<PredatorPreyGridSimulation> setup) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY)) {
            var planted = plantDuplicates(sim, holders);
            var holdersAtStart = holdersOf(sim, planted);
            setup.accept(sim);
            var digests = new ArrayList<String>();
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                digests.add(digest(sim));
            }
            int duplicates = 0;
            var seen = new TreeSet<String>();
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var id : bubble.getEntities()) {
                    if (!seen.add(id)) {
                        duplicates++;
                    }
                }
            }
            long refusals = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR
                                                              && e.getFormattedMessage().contains("it already holds that id")).count();
            var holdersAtEnd = holdersOf(sim, planted);
            int changed = 0;
            for (var id : planted) {
                if (!holdersAtStart.get(id).equals(holdersAtEnd.get(id))) {
                    changed++;
                }
            }
            return new Run(digests, duplicates, refusals, changed);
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

    private static void assertSameInTheThreeOrders(Holders holders, Run grid) {
        Comparator<EnhancedBubble.EntityRecord> byId = Comparator.comparing(EnhancedBubble.EntityRecord::id);
        var reversedEntities = run(holders, sim -> sim.setEntityOrder(byId.reversed()));
        var reversedBoth = run(holders, sim -> {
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

    /** Every planted id in all six leaves: every move of one is refused, in grid order, reversed entities, and reversed entities and leaves. */
    @Test
    void idsHeldBySixLeavesGiveTheSameTrajectoryInGridOrderReversedEntitiesAndReversedEntitiesAndLeaves() {
        var grid = run(ALL_SIX, sim -> { });
        assertTrue(grid.duplicatesAtEnd() > 0, "the run still holds the duplicate at the end, or it shows nothing about refusals");
        assertTrue(grid.refusals() > 0, "a move into the leaf that holds the other copy was refused at least once, or the test shows nothing");
        assertSameInTheThreeOrders(ALL_SIX, grid);
    }

    /**
     * Each planted id in two or three leaves: a copy can leave and a later move into its leaf is accepted or refused.
     * The run must show both, or it does not exercise what the six-leaf variant cannot.
     */
    @Test
    void idsHeldByTwoOrThreeLeavesGiveTheSameTrajectoryInGridOrderReversedEntitiesAndReversedEntitiesAndLeaves() {
        var grid = run(TWO_OR_THREE, sim -> { });
        assertTrue(grid.duplicatesAtEnd() > 0, "a duplicate is still held at the end, or it shows nothing about refusals");
        assertTrue(grid.refusals() > 0, "a move into a leaf that holds another copy was refused at least once");
        assertTrue(grid.plantedIdsWhoseHoldersChanged() > 0,
                   "a move of a planted id was accepted at least once (its set of holding leaves changed), or the test shows nothing about acceptance");
        assertSameInTheThreeOrders(TWO_OR_THREE, grid);
    }
}
