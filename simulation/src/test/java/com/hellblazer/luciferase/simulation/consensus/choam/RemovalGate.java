/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * The gate on phase 3 of RDR-025, as the owner fixed it on 2026-12-24, over the lines that
 * {@code E2SilentMemberTest.recoveryAfterAMemberIsRemoved} writes to {@code e2-removal.txt}.
 * <p>
 * In each run a committee member is stopped. All 12 runs must pass: 5 and 7 members, unit timeouts of 1 and 5 seconds,
 * three runs each, at default epoch length. A run passes when, within 60 seconds of Fireflies removing the stopped
 * member, five transactions in a row are each decided within the {@link #limit}; the harness records that as
 * {@code normal}. The limit is three times the run's 95th percentile of decision times from before the stop, the
 * {@code p95} of its {@code before} figures, and never under 1 second. A run whose 95th percentile from before the stop
 * is over {@link #VOID_ABOVE_MILLIS} is void, whatever its outcome, and is repeated.
 * <p>
 * Changing any of these changes criteria declared in advance, and goes back to the owner.
 *
 * @author hal.hildebrand
 */
final class RemovalGate {

    /**
     * A run whose 95th percentile before the stop is above this is void. Provisional until phase 1 is rerun on the Delos
     * release the gate is run on.
     */
    static final int VOID_ABOVE_MILLIS = 2_000;

    /** The runs the gate asks for: each size with each unit timeout, a number of times. */
    record Matrix(List<Integer> members, List<Integer> unitTimeouts, int runs) {
        static final Matrix DECLARED = new Matrix(List.of(5, 7), List.of(1, 5), 3);
    }

    /** What one result line says about its run. */
    record Run(int members, int unitTimeoutSeconds, int number, boolean removed, boolean normal,
               double beforeP95Millis) {
        private String name() {
            return "members=%d unitTimeout=%ds run %d".formatted(members, unitTimeoutSeconds, number);
        }
    }

    /** Whether the gate is passed, with a finding for each run that is void or failed and for each thing missing. */
    record Verdict(boolean passed, List<String> findings) {
    }

    private static final String  FORMAT = "E2 removal members=%d unitTimeout=%ds run %d: removed=%s after %d ms, "
    + "normal=%s after %d ms from the stop, before {%s} from the stop on {%s}";
    private static final Pattern LINE   = Pattern.compile(
    "E2 removal members=(\\d+) unitTimeout=(\\d+)s run (\\d+): removed=(true|false) after \\d+ ms, "
    + "normal=(true|false) after \\d+ ms from the stop, before \\{[^}]*\\bp95=(NaN|\\d+)ms[^}]*} "
    + "from the stop on \\{[^}]*}");

    private RemovalGate() {
    }

    /** How long each of the five transactions may take after the stop. */
    static Duration limit(double beforeP95Millis) {
        return Duration.ofMillis((long) Math.max(1_000, 3 * beforeP95Millis));
    }

    static boolean isVoid(double beforeP95Millis) {
        return beforeP95Millis > VOID_ABOVE_MILLIS;
    }

    /**
     * Whether the run this result line records is void, as {@link #judge} reads it: from the whole milliseconds of the
     * line. What repeats a void run asks this, so that it repeats exactly the runs the judge does not count.
     *
     * @throws IllegalArgumentException if the text is not a result line
     */
    static boolean isVoid(String line) {
        return isVoid(parse(line).beforeP95Millis());
    }

    /** The result line of one run; {@code before} and {@code after} are the load's figures. */
    static String line(int members, int unitTimeoutSeconds, int number, boolean removed, long removedAfterMillis,
                       boolean normal, long normalAfterMillis, Object before, Object after) {
        return FORMAT.formatted(members, unitTimeoutSeconds, number, removed, removedAfterMillis, normal,
                                normalAfterMillis, before, after);
    }

    /**
     * @throws IllegalArgumentException if the text is not a result line
     */
    static Run parse(String line) {
        var match = LINE.matcher(line);
        if (!match.matches()) {
            throw new IllegalArgumentException("Not a removal result: " + line);
        }
        return new Run(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                       Integer.parseInt(match.group(3)), Boolean.parseBoolean(match.group(4)),
                       Boolean.parseBoolean(match.group(5)), Double.parseDouble(match.group(6)));
    }

    static Verdict judge(List<String> lines, Matrix matrix) {
        var findings = new ArrayList<String>();
        var counted = new ArrayList<Run>();
        var passed = true;
        for (int i = 0; i < lines.size(); i++) {
            Run run;
            try {
                run = parse(lines.get(i));
            } catch (IllegalArgumentException e) {
                findings.add("malformed line %d: %s".formatted(i + 1, lines.get(i)));
                passed = false;
                continue;
            }
            if (!matrix.members().contains(run.members()) || !matrix.unitTimeouts().contains(run.unitTimeoutSeconds())) {
                findings.add("not in the matrix: " + run.name());
                passed = false;
            } else if (isVoid(run.beforeP95Millis())) {
                findings.add("void: %s: p95 before the stop %.0f ms".formatted(run.name(), run.beforeP95Millis()));
            } else {
                counted.add(run);
                // a run that decided nothing before the stop has no p95; it is not void, and it has not passed
                if (!run.removed() || !run.normal() || Double.isNaN(run.beforeP95Millis())) {
                    findings.add("failed: %s: removed=%s normal=%s p95 before the stop %.0f ms".formatted(
                    run.name(), run.removed(), run.normal(), run.beforeP95Millis()));
                    passed = false;
                }
            }
        }
        var wanted = IntStream.rangeClosed(1, matrix.runs()).boxed().toList();
        for (var members : matrix.members()) {
            for (var timeout : matrix.unitTimeouts()) {
                var numbers = counted.stream()
                                     .filter(r -> r.members() == members && r.unitTimeoutSeconds() == timeout)
                                     .map(Run::number)
                                     .sorted()
                                     .toList();
                if (numbers.equals(wanted)) {
                    continue;
                }
                var cell = "members=%d unitTimeout=%ds".formatted(members, timeout);
                findings.add(numbers.size() < matrix.runs() ? "%s: %d of %d runs".formatted(cell, numbers.size(),
                                                                                           matrix.runs())
                                                            : "%s: runs %s, not 1 to %d".formatted(cell, numbers,
                                                                                                  matrix.runs()));
                passed = false;
            }
        }
        return new Verdict(passed, List.copyOf(findings));
    }
}
