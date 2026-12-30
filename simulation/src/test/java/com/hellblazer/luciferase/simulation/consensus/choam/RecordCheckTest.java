/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupPlan.Site;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That {@link RecordCheck} finds each fault it is there for, in records made with {@link NodeRecords}.
 *
 * @author hal.hildebrand
 */
class RecordCheckTest {

    private static final Point3d  A      = new Point3d(1, 1, 1);
    private static final Point3d  B      = new Point3d(2, 2, 2);
    private static final Point3d  C      = new Point3d(3, 3, 3);
    private static final Duration CLOCKS = Duration.ofMillis(100);
    private static final long     MS     = 1_000_000L;

    @TempDir
    private static Path       identities;
    private static List<Site> sites;

    @TempDir
    private Path      world;
    private WorldPlan plan;
    /** The reading of {@link System#nanoTime} that the times of a test count from. */
    private long      zero;

    @BeforeAll
    static void makeIdentities() {
        sites = WorldPlan.identities(identities, List.of("a:1", "b:1"));
    }

    @BeforeEach
    void setUp() throws IOException {
        plan = WorldPlan.of(sites, 1);
        zero = System.nanoTime() - 10_000 * MS;
        for (int i = 0; i < 2; i++) {
            Files.createDirectories(directory(i));
        }
    }

    @Test
    void aCleanHandoverHasOnePauseAndNoViolation() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(a, 0, 0, 0, B, B, 50);
            step(b, 1, 0, 1, B, C, 250);
            finish(a, List.of(), 1, "same");
            finish(b, List.of("e"), 1, "same");
        }
        var outcome = check();
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.handovers());
        assertEquals(1, outcome.created());
        assertEquals(1, outcome.running());
        assertEquals(0, outcome.unchecked());
        // the two clocks are read one after the other, so it may be a little off
        assertTrue(Pattern.compile("pause p50=(19[5-9]|20[0-5])ms").matcher(outcome.report()).find(), outcome.report());
    }

    @Test
    void anEntityMayGoOnAtItsVersionWhereItsRegionWasGiven() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            a.given("e", new Incarnation(sites.get(0).id(), 0), 0, sites.get(1).id(), 0);
            step(b, 1, 0, 0, B, C, 250);
            b.given("e", new Incarnation(sites.get(1).id(), 0), 0, sites.get(0).id(), 0);
            step(a, 0, 0, 0, C, A, 500);
            finish(a, List.of("e"), null, "same");
            finish(b, List.of(), null, "same");
        }
        var outcome = check();
        assertEquals(List.of(), outcome.violations());
        assertEquals(2, outcome.handovers());
    }

    @Test
    void anEntityWhoseRegionWasGivenGoesOnWhereItWas() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            a.given("e", new Incarnation(sites.get(0).id(), 0), 0, sites.get(1).id(), 0);
            step(b, 1, 0, 0, C, C, 250);
        }
        assertViolation("e jumped");
    }

    @Test
    void anEntityThatArrivesSomewhereElseIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(b, 1, 0, 1, C, C, 250);
        }
        assertViolation("e jumped");
    }

    @Test
    void anEntityThatTwoNodesRunAtOnceIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(b, 1, 0, 1, B, C, 50);
            step(a, 0, 0, 0, B, B, 1_000);
        }
        assertViolation("at once");
    }

    @Test
    void anOverlapWithinWhatTheClocksDifferIsNone() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 100);
            step(b, 1, 0, 1, B, C, 50);
            finish(a, List.of(), 1, "same");
            finish(b, List.of("e"), 1, "same");
        }
        assertEquals(List.of(), check().violations());
    }

    @Test
    void twoNodesWithOneVersionAreFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 1, A, A, 0);
            step(b, 1, 0, 1, A, A, 250);
        }
        assertViolation("ran twice");
    }

    @Test
    void aJumpWithinAStintIsFound() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(a, 0, 0, 0, C, C, 50);
        }
        assertViolation("jumped");
    }

    @Test
    void aLostEntityIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(b, 1, 0, 1, B, C, 250);
            finish(a, List.of(), 1, "same");
            finish(b, List.of(), 1, "same");
        }
        assertViolation("runs on [] and not on [1]");
    }

    @Test
    void mapsThatDifferAreFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(b, 1, 0, 1, B, C, 250);
            finish(a, List.of(), 1, "one");
            finish(b, List.of("e"), 1, "another");
        }
        assertViolation("maps differ");
    }

    @Test
    void whatAKilledNodeLeftOpenIsCountedAndNotJudged() throws IOException {
        // not closed, so its last step is never written
        var a = start(0, 0);
        a.created(List.of("e"));
        step(a, 0, 0, 0, A, B, 0);
        Files.writeString(directory(0).resolve("records-0.jsonl"), "{\"kind\":\"be", StandardOpenOption.APPEND);
        try (var b = start(1, 0)) {
            step(b, 1, 0, 1, B, C, 250);
            finish(b, List.of("e"), 1, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.unchecked());
    }

    @Test
    void anEntityThatNeverMovedIsGoneWithItsCreator() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
        }
        try (var b = start(1, 0)) {
            finish(b, List.of(), null, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.gone());
    }

    @Test
    void anEntityOfANodeThatIsNotThereWaitsForIt() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
        }
        try (var b = start(1, 0)) {
            finish(b, List.of(), 0, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.waiting());
    }

    @Test
    void aNodeThatCameBackMayGoOnFromWhereItsVersionBegan() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 1, A, B, 0);
        }
        try (var again = start(0, 1); var b = start(1, 0)) {
            step(again, 0, 1, 1, A, B, 5_000);
            finish(again, List.of("e"), 0, "same");
            finish(b, List.of(), 0, "same");
        }
        var outcome = check();
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.rewound());
    }

    @Test
    void aNodeThatCameBackAfterAKillHasToGoOnFromWhereItsVersionBegan() throws IOException {
        // not closed, so its last step is never written
        var a = start(0, 0);
        a.created(List.of("e"));
        step(a, 0, 0, 1, A, B, 0);
        try (var again = start(0, 1)) {
            step(again, 0, 1, 1, C, C, 5_000);
        }
        assertViolation("wrong place");
    }

    @Test
    void aNodeThatCameBackMayGoOnFromTheSnapshotOnceTheLogHasTheArrival() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
        }
        try (var b = start(1, 0)) {
            b.moved("e", 1, A, true);
            step(b, 1, 0, 1, B, C, 250);
        }
        try (var again = start(1, 1)) {
            again.moved("e", 1, A, true);
            again.settled("e", 1, false);
            step(again, 1, 1, 1, A, A, 5_000);
            finish(again, List.of("e"), 1, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.rewound());
    }

    @Test
    void anOwnerMayBeginAtTheSnapshotOnceTheSourceHasReleasedTheEntity() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, C, 0);
        }
        try (var b = start(1, 0)) {
            b.moved("e", 1, B, true);
            b.settled("e", 1, true);
            step(b, 1, 0, 1, B, B, 250);
            finish(b, List.of("e"), 1, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.rewound());
    }

    /** A node that is given a checkpoint says of its moves again, and cannot tell a release from an arrival. */
    @Test
    void aReleaseIsNotForgottenWhenTheMoveIsToldAgain() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, C, 0);
        }
        try (var b = start(1, 0)) {
            b.moved("e", 1, B, true);
            b.settled("e", 1, true);
            b.moved("e", 1, B, false);
            b.settled("e", 1, false);
            step(b, 1, 0, 1, B, B, 250);
            finish(b, List.of("e"), 1, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.rewound());
    }

    @Test
    void anOwnerThatBeginsBeforeTheStateHasComeIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, C, 0);
            b.moved("e", 1, B, true);
            step(b, 1, 0, 1, B, B, 250);
            b.settled("e", 1, true); // too late
        }
        assertViolation("e jumped");
    }

    @Test
    void anEntityWhoseStateIsOwedByANodeThatIsNotThereWaitsForIt() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
        }
        try (var b = start(1, 0)) {
            b.write("final", "height", 1, "maps", "same", "undecided", 0, "running", List.of(), "owners", Map.of("e", 1),
                    "awaited", Map.of("e", 0), "outside", List.of());
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.waiting());
    }

    @Test
    void aWaitThatNeverEndsBetweenTwoNodesIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            step(b, 1, 0, 1, B, C, 250);
            for (var records : List.of(a, b)) {
                records.write("final", "height", 1, "maps", "same", "undecided", 0, "running",
                              records == b ? List.of("e") : List.of(), "owners", Map.of("e", 1), "awaited", Map.of("e", 0),
                              "outside", List.of());
            }
        }
        assertViolation("still waits for the state of e from node 0");
    }

    @Test
    void anEndThatWasNoneIsNotTakenForOne() throws IOException {
        var a = start(0, 0);
        a.created(List.of("e"));
        step(a, 0, 0, 0, A, B, 0);
        a.sweep(); // it has stood still for long enough
        step(a, 0, 0, 0, B, C, 9_990);
        try (var b = start(1, 0)) {
            step(b, 1, 0, 1, C, C, 9_995);
            finish(b, List.of("e"), 1, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.unchecked());
    }

    @Test
    void whatAnotherNodeTookOverMayGoOnFromABackup() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            cutOff(a);
            b.over(sites.get(0).id(), 7);
            step(b, 1, 0, 0, C, C, 10_050);
            finish(b, List.of("e"), null, "same");
        }
        var outcome = check(0);
        assertEquals(List.of(), outcome.violations());
        assertEquals(1, outcome.rewound());
        assertEquals(1, outcome.running());
    }

    @Test
    void anEntityThatNobodyTookOverIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            cutOff(a);
            b.over(sites.get(0).id(), 7);
            finish(b, List.of(), null, "same");
        }
        assertTrue(check(0).violations().stream().anyMatch(v -> v.startsWith("e runs on []")));
    }

    @Test
    void anEntityThatWasTakenOverBeforeTheRunEndedIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            cutOff(a);
            step(b, 1, 0, 0, B, B, 250);
            b.over(sites.get(0).id(), 7);
            finish(b, List.of("e"), null, "same");
        }
        assertTrue(check(0).violations().stream().anyMatch(v -> v.contains("ran twice")));
    }

    @Test
    void aNodeThatRunsOnAfterItsRunEndedIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            cutOff(a);
            b.over(sites.get(0).id(), 7);
            step(a, 0, 0, 0, B, B, 10_500);
            finish(b, List.of("e"), null, "same");
        }
        assertTrue(check(0).violations().stream().anyMatch(v -> v.contains("after the log had ended its run")));
    }

    /** Node 0 has a run that the log calls 7, and stops the entity where it cannot reach the log. */
    private void cutOff(NodeRecords a) {
        plan = plan.withLease(10_000);
        a.opened(new Incarnation(sites.get(0).id(), 0), 7);
        a.created(List.of("e"));
        step(a, 0, 0, 0, A, B, 0);
    }

    @Test
    void aRunThatNobodySawTheEndOfIsNotSound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
        }
        assertTrue(check(0, 1).violations().stream().anyMatch(v -> v.startsWith("No node wrote")));
        assertViolation("node 0 did not write");
    }

    @Test
    void anEntityThatStaysInTheRegionOfAnotherNodeIsFound() throws IOException {
        try (var a = start(0, 0); var b = start(1, 0)) {
            a.created(List.of("e"));
            step(a, 0, 0, 0, A, B, 0);
            finish(a, List.of("e"), 0, "same", 1);
            finish(b, List.of(), 0, "same");
        }
        assertViolation("in the region of node 1");
    }

    @Test
    void recordsOrEntitiesThatAreMissingAreFound() throws IOException {
        try (var a = start(0, 0)) {
            finish(a, List.of(), null, "same");
        }
        assertViolation("no records of node 1");
        assertViolation("0 entities were created, and not 1");
    }

    @Test
    void whatIsWrongInTheMiddleOfAFileIsNotPassedOver() throws IOException {
        try (var a = start(0, 0)) {
            a.created(List.of("e"));
        }
        Files.writeString(directory(0).resolve("records-0.jsonl"), "{\"kind\n{\"kind\":\"phase\"}\n",
                          StandardOpenOption.APPEND);
        assertThrows(IOException.class, this::check);
    }

    @Test
    void thePlanIsTheSameAfterItIsReadBack() throws IOException {
        plan.write(world);
        var read = WorldPlan.read(world);
        assertEquals(plan.members(), read.members());
        assertEquals(plan.nonce(), read.nonce());
        assertEquals(plan.choam(), read.choam());
        assertEquals(plan.sites().stream().map(Site::endpoint).toList(), read.sites().stream().map(Site::endpoint).toList());
    }

    private void assertViolation(String text) throws IOException {
        var violations = check().violations();
        assertTrue(violations.stream().anyMatch(v -> v.contains(text)), () -> "None with '" + text + "': " + violations);
    }

    private RecordCheck.Outcome check(Integer... absent) throws IOException {
        return RecordCheck.check(plan, IntStream.range(0, 2).mapToObj(this::directory).toList(), CLOCKS, Set.of(absent));
    }

    private Path directory(int node) {
        return world.resolve("node-" + node);
    }

    private NodeRecords start(int node, int start) throws IOException {
        var records = new NodeRecords(directory(node), start);
        records.write("start", "node", node, "start", start);
        return records;
    }

    /**
     * @param owner   the node that the maps give the entity to; null if it is in none
     * @param outside the nodes in whose regions this one still runs entities
     */
    private static void finish(NodeRecords records, List<String> running, Integer owner, String maps, int... outside) {
        records.write("final", "height", 1, "maps", maps, "undecided", 0, "running", running, "owners",
                      Stream.ofNullable(owner).collect(Collectors.toMap(o -> "e", o -> o)), "awaited", Map.of(),
                      "outside", outside);
    }

    private void step(NodeRecords records, int node, int start, long version, Point3d begin, Point3d end, long ms) {
        records.step("e", new Incarnation(sites.get(node).id(), start), version, begin, end, zero + ms * MS);
    }
}
