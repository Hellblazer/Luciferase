/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.choam.RemovalGate.Matrix.DECLARED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The criteria of the phase 3 gate of RDR-025, judged over fixed result lines.
 *
 * @author hal.hildebrand
 */
class RemovalGateTest {

    @Test
    void theLimitIsThreeTimesTheUsualAndNeverUnderASecond() {
        assertEquals(1_000, RemovalGate.limit(100).toMillis());
        assertEquals(1_000, RemovalGate.limit(333).toMillis());
        assertEquals(1_500, RemovalGate.limit(500).toMillis());
        assertEquals(6_000, RemovalGate.limit(2_000).toMillis());
    }

    @Test
    void aLineOfTheHarnessIsRead() {
        var run = RemovalGate.parse(
        "E2 removal members=7 unitTimeout=5s run 2: removed=true after 2113 ms, normal=false after 62171 ms from the "
        + "stop, before {submitted=300 decided=299 median=412ms p95=961ms longest=1729ms} from the stop on "
        + "{submitted=3720 decided=12 median=9126ms p95=13000ms longest=39000ms}");

        assertEquals(new RemovalGate.Run(7, 5, 2, true, false, 961), run);
    }

    @Test
    void twelvePassingRunsPass() {
        var verdict = RemovalGate.judge(matrix(), DECLARED);

        assertTrue(verdict.passed(), verdict.toString());
        assertEquals(List.of(), verdict.findings());
    }

    @Test
    void oneRunThatDoesNotReturnToNormalFailsTheGate() {
        var lines = matrix();
        lines.set(4, line(5, 5, 2, true, false, "500"));

        assertNotPassed(lines, "failed: members=5 unitTimeout=5s run 2");
    }

    @Test
    void aMemberThatIsNotRemovedFailsTheRun() {
        var lines = matrix();
        lines.set(0, line(5, 1, 1, false, true, "500"));

        assertNotPassed(lines, "failed: members=5 unitTimeout=1s run 1");
    }

    @Test
    void aRunSlowBeforeTheStopIsVoidAndItsCellIsThenShort() {
        var lines = matrix();
        lines.set(6, line(7, 1, 1, true, true, "2001"));

        assertNotPassed(lines, "void: members=7 unitTimeout=1s run 1", "members=7 unitTimeout=1s: 2 of 3 runs");
    }

    @Test
    void aVoidRunThatIsRepeatedDoesNotCount() {
        var lines = matrix();
        // void whatever its outcome, then repeated under the same number
        lines.add(6, line(7, 1, 1, true, false, "2500"));

        var verdict = RemovalGate.judge(lines, DECLARED);

        assertTrue(verdict.passed(), verdict.toString());
        assertEquals(1, verdict.findings().size(), verdict.toString());
        assertTrue(verdict.findings().getFirst().startsWith("void: members=7 unitTimeout=1s run 1"),
                   verdict.toString());
    }

    @Test
    void twoSecondsBeforeTheStopIsNotVoid() {
        var lines = matrix();
        lines.set(6, line(7, 1, 1, true, true, "2000"));

        var verdict = RemovalGate.judge(lines, DECLARED);

        assertTrue(verdict.passed(), verdict.toString());
        assertEquals(List.of(), verdict.findings());
    }

    /** Around 2000 ms the line's whole milliseconds and the figure they were made from fall on either side of void. */
    @Test
    void whatRepeatsARunAndTheJudgeAgreeOnWhichRunsAreVoid() {
        for (var p95 : List.of(1_999.6, 2_000.4, 2_000.5, 2_000.6)) {
            var line = RemovalGate.line(5, 1, 1, true, 2_000, true, 5_000, new LoadDriver.Figures(300, 300, 400, p95, 3_000),
                                        new LoadDriver.Figures(900, 800, 700, 4_000, 9_000));
            var judged = RemovalGate.judge(List.of(line), DECLARED)
                                    .findings()
                                    .stream()
                                    .anyMatch(f -> f.startsWith("void:"));

            assertEquals(judged, RemovalGate.isVoid(line), "p95 " + p95 + ": " + line);
        }
    }

    @Test
    void aRunThatDecidedNothingBeforeTheStopFailsAndIsNotVoid() {
        var lines = matrix();
        lines.set(2, line(5, 1, 3, true, true, "NaN"));

        assertNotPassed(lines, "failed: members=5 unitTimeout=1s run 3");
    }

    @Test
    void anEmptyFilePassesNothing() {
        assertNotPassed(List.of(), "members=5 unitTimeout=1s: 0 of 3 runs", "members=7 unitTimeout=5s: 0 of 3 runs");
    }

    @Test
    void aMalformedLineFailsTheGate() {
        for (var bad : List.of("nothing of the kind",
                               "E2 removal members=5 unitTimeout=1s run 1: removed=true after 3 ms, normal=true",
                               line(5, 1, 1, true, true, "fast"))) {
            var lines = matrix();
            lines.add(bad);

            assertNotPassed(lines, "malformed line 13");
        }
    }

    @Test
    void aRunRecordedTwiceFailsTheGate() {
        var lines = matrix();
        lines.add(line(5, 1, 1, true, true, "500"));

        assertNotPassed(lines, "members=5 unitTimeout=1s: runs [1, 1, 2, 3], not 1 to 3");
    }

    @Test
    void aRunOutsideTheMatrixFailsTheGate() {
        var lines = matrix();
        lines.add(line(4, 1, 1, true, true, "500"));

        assertNotPassed(lines, "not in the matrix: members=4 unitTimeout=1s run 1");
    }

    @Test
    void theDeclaredMatrixIsTwelveRuns() {
        assertEquals(new RemovalGate.Matrix(List.of(5, 7), List.of(1, 5), 3), DECLARED);
        assertEquals(12, matrix().size());
    }

    private static void assertNotPassed(List<String> lines, String... findings) {
        var verdict = RemovalGate.judge(lines, DECLARED);
        assertFalse(verdict.passed(), verdict.toString());
        for (var finding : findings) {
            assertTrue(verdict.findings().stream().anyMatch(f -> f.startsWith(finding)),
                       "no finding '" + finding + "' in " + verdict);
        }
    }

    /** The twelve runs of the declared matrix, all passing, as the harness writes them. */
    private static List<String> matrix() {
        var lines = new ArrayList<String>();
        for (var members : List.of(5, 7)) {
            for (var timeout : List.of(1, 5)) {
                for (int run = 1; run <= 3; run++) {
                    lines.add(line(members, timeout, run, true, true, "500"));
                }
            }
        }
        return lines;
    }

    private static String line(int members, int timeout, int run, boolean removed, boolean normal, String p95) {
        return RemovalGate.line(members, timeout, run, removed, 2_000, normal, 5_000,
                                "submitted=300 decided=300 median=400ms p95=%sms longest=1500ms".formatted(p95),
                                "submitted=900 decided=800 median=700ms p95=4000ms longest=9000ms");
    }
}
