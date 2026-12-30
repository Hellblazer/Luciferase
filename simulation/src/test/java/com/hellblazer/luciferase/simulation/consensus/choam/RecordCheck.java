/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;

import javax.vecmath.Point3d;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Puts the {@link NodeRecords} of all nodes together, after the run: whether an entity was lost, run by two nodes or
 * moved on the way between them, and the times. It is to {@link OwnershipNodeMain} what {@link EntityHistory} and
 * {@link OwnershipSimulation#settle} are to the simulation in one process, and the rules are those of the former.
 * <p>
 * If the nodes take over from one another, an entity that ran on a node whose run the log has ended goes on from that
 * node's last backup. Where that was the records do not say, so the place is not checked, and it is counted as rewound
 * if it is another than the last. {@link NodeTakeoverTest} checks the place, in one process.
 * <p>
 * A run is judged only as a whole: every node of the plan has to have records, and a final but for those that are named as
 * absent. A stint that a kill has left without its end cannot be compared with the next one on another node. Those are
 * counted, not passed over.
 *
 * @author hal.hildebrand
 */
final class RecordCheck {

    /**
     * What came of a run.
     *
     * @param violations what went wrong; empty if nothing did
     * @param handovers  how often an entity went from one node to another
     * @param unchecked  the stints without an end that another stint follows
     * @param rewound    how often an entity went on from an earlier place, as {@link EntityHistory#rewound} says
     * @param finals     the nodes that wrote what they held at the end
     * @param created    how many entities were created, of which at the end {@code running} were run by some node,
     *                   {@code waiting} belonged to a node without a final, or waited for its state from one, and {@code gone} had never changed nodes when
     *                   their creator stopped
     */
    record Outcome(List<String> violations, int handovers, int unchecked, int rewound, Set<Integer> finals, int created,
                   int running, int waiting, int gone, String report) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * What a node's copy of the log had said, so far, of the last move of an entity.
     *
     * @param settled  whether it no longer waited for the state
     * @param released whether that was because the source had lost it
     */
    private record Said(long version, Point3d snapshot, boolean settled, boolean released) {
    }

    private static final class Stint {
        /** Counts the runs of the node over all its starts, as {@link Incarnation#start} does. */
        private final int     start;
        /** The run by its number in the log, or null if the records do not name it. */
        private final Long    run;
        private final int     node;
        private final long    version;
        private final long    beganAt;
        private final Point3d begin;
        /** What the node knew of the version as it began; null for an entity that has never moved. */
        private final Said    said;
        private       long    endedAt;
        private       Point3d end;
        /** The member that goes on with the entity at the same version, or null: its region was not given away. */
        private       String  givenTo;

        private Stint(int node, int start, Long run, JsonNode line, Said said) {
            this.node = node;
            this.start = start;
            this.run = run;
            this.version = line.get("version").asLong();
            this.beganAt = line.get("time").asLong();
            this.begin = place(line);
            this.said = said != null && said.version == version ? said : null;
        }
    }

    /** One start of one node, with its lines but for those of the stints: days of these do not fit into memory as JSON. */
    private record Run(int node, int start, List<JsonNode> lines) {
        List<JsonNode> of(String kind) {
            return lines.stream().filter(l -> l.get("kind").asText().equals(kind)).toList();
        }
    }

    private final WorldPlan                plan;
    private final long                     clocksDiffer;
    private final Set<Integer>             absent;
    private final List<Run>                runs       = new ArrayList<>();
    private final Map<String, List<Stint>> stints     = new TreeMap<>();
    private final List<String>             violations = new ArrayList<>();
    /** When a node first noted the end of a run. */
    private final Map<Long, Long>          over       = new HashMap<>();
    private final List<Long>               pauses     = new ArrayList<>();
    private final Set<String>              moved      = new HashSet<>();
    private       int                      unchecked;
    private       int                      rewound;

    private RecordCheck(WorldPlan plan, Duration clocksDiffer, Set<Integer> absent) {
        this.plan = plan;
        this.absent = absent;
        this.clocksDiffer = clocksDiffer.toNanos();
    }

    /**
     * @param directories  the nodes' directories, or copies of the records in them, in any order
     * @param clocksDiffer by how much the machines' clocks may differ
     * @param absent       the nodes that were taken out before the end; any other has to have a final
     */
    static Outcome check(WorldPlan plan, Collection<Path> directories, Duration clocksDiffer, Set<Integer> absent)
    throws IOException {
        var check = new RecordCheck(plan, clocksDiffer, absent);
        for (var directory : directories) {
            try (var files = Files.newDirectoryStream(directory, "records-*.jsonl")) {
                for (var file : files) {
                    check.runs.add(check.read(file));
                }
            }
        }
        var distinct = check.runs.stream().map(r -> r.node + "/" + r.start).distinct().count();
        if (distinct != check.runs.size() || check.runs.isEmpty()) {
            throw new IllegalArgumentException("No records, or the same ones twice, in " + directories);
        }
        check.runs.sort(Comparator.comparingInt(Run::node).thenComparingInt(Run::start));
        return check.outcome();
    }

    private Run read(Path file) throws IOException {
        Run run = null;
        Long open = null;
        var again = 0; // how often the node began another run in this start
        var present = new HashMap<String, Stint>();
        var said = new HashMap<String, Said>();
        try (var in = Files.newBufferedReader(file)) {
            var number = 0;
            for (var text = in.readLine(); text != null; text = in.readLine()) {
                number++;
                JsonNode line;
                try {
                    line = JSON.readTree(text);
                } catch (JsonProcessingException e) {
                    if (in.readLine() != null) {
                        throw new IOException("Line " + number + " of " + file, e);
                    }
                    break; // a kill has cut the last one
                }
                if (run == null) {
                    if (!line.path("kind").asText().equals("start")) {
                        break;
                    }
                    run = new Run(line.get("node").asInt(), line.get("start").asInt(), new ArrayList<>());
                }
                switch (line.get("kind").asText()) {
                    case "begin" -> {
                        var stint = new Stint(run.node, run.start * 1000 + again, open, line, said.get(line.get("entity").asText()));
                        present.put(line.get("entity").asText(), stint);
                        stints.computeIfAbsent(line.get("entity").asText(), id -> new ArrayList<>()).add(stint);
                    }
                    case "end" -> {
                        var stint = present.get(line.get("entity").asText());
                        if (stint == null || stint.version != line.get("version").asLong()) {
                            violations.add("node %d: an end without its beginning: %s".formatted(run.node, line));
                        } else {
                            stint.end = place(line);
                            stint.endedAt = line.get("time").asLong();
                        }
                    }
                    // of a version that the node has said of already, nothing is new: a checkpoint tells of it again
                    case "moved" -> said.merge(line.get("entity").asText(),
                                               new Said(line.get("version").asLong(), place(line),
                                                        !line.get("awaited").asBoolean(), false),
                                               (was, is) -> was.version == is.version ? was : is);
                    case "settled" -> said.computeIfPresent(line.get("entity").asText(), (id, was) ->
                    was.version != line.get("version").asLong() ? was
                                                                : new Said(was.version, was.snapshot, true,
                                                                           was.released || line.get("released").asBoolean()));
                    case "given" -> {
                        var stint = present.get(line.get("entity").asText());
                        if (stint != null && stint.version == line.get("version").asLong()) {
                            stint.givenTo = line.get("to").asText();
                        }
                    }
                    case "opened" -> {
                        again += open == null ? 0 : 1;
                        open = line.get("run").asLong();
                    }
                    case "over" -> over.merge(line.get("run").asLong(), line.get("at").asLong(), Math::min);
                    case "resume" -> { // the end before it was none
                        var stint = present.get(line.get("entity").asText());
                        if (stint != null) {
                            stint.end = null;
                        }
                    }
                    default -> run.lines.add(line);
                }
            }
        }
        if (run == null) {
            throw new IOException("Not the records of a node: " + file);
        }
        return run;
    }

    private static Point3d place(JsonNode line) {
        var place = line.get("place");
        return new Point3d(place.get(0).asDouble(), place.get(1).asDouble(), place.get(2).asDouble());
    }

    private Outcome outcome() {
        for (var run : runs) {
            run.of("violation").forEach(l -> violations.add("node %d: %s".formatted(run.node, l.get("what").asText())));
        }
        stints.forEach(this::follow);
        return tally();
    }

    /** Runs the stints of an entity through {@link EntityHistory}, in the order of its versions. */
    private void follow(String id, List<Stint> of) {
        of.sort(Comparator.<Stint>comparingLong(s -> s.version).thenComparingLong(s -> s.beganAt));
        var history = new EntityHistory();
        for (int i = 0; i < of.size(); i++) {
            var stint = of.get(i);
            var next = i + 1 < of.size() ? of.get(i + 1) : null;
            var by = new Incarnation(plan.sites().get(stint.node).id(), stint.start);
            var end = stint.end;
            var ended = stint.run == null ? null : over.get(stint.run);
            if (ended != null && stint.endedAt > ended + clocksDiffer) {
                violations.add("%s ran on node %d for %d ms after the log had ended its run".formatted(id, stint.node,
                                                                                                      (stint.endedAt - ended)
                                                                                                      / 1_000_000));
            }
            var taken = ended != null && next != null && !stint.run.equals(next.run)
                        && next.beganAt + clocksDiffer >= ended;
            if (taken && end != null && !end.equals(next.begin)) {
                rewound++;
                end = next.begin;
            }
            if (end == null && next != null) {
                if (!taken && next.node == stint.node && next.version == stint.version) {
                    end = stint.begin; // the node has started again, and has to take the entity up from here
                } else {
                    unchecked++;
                    end = next.begin;
                }
            }
            if (stint.said != null) {
                history.moved(id, stint.version, stint.said.snapshot, true);
                if (stint.said.settled) {
                    history.settled(id, stint.version, stint.said.released);
                }
            }
            history.step(id, by, stint.version, stint.begin, stint.begin, stint.beganAt);
            history.step(id, by, stint.version, stint.begin, end == null ? stint.begin : end,
                         Math.max(stint.beganAt, stint.endedAt));
            if (stint.givenTo != null) {
                plan.members().stream().filter(m -> m.toString().equals(stint.givenTo)).forEach(
                to -> history.given(id, by, stint.version, to, stint.endedAt));
            }
            if (taken) {
                history.opened(by, stint.run);
                history.over(by.node(), stint.run);
            }
            if (next != null && next.node != stint.node) {
                moved.add(id);
                if (stint.end != null) {
                    pauses.add(next.beganAt - stint.endedAt);
                    if (next.beganAt + clocksDiffer < stint.endedAt) {
                        violations.add("%s ran on nodes %d and %d at once, for %d ms".formatted(id, stint.node, next.node,
                                                                                              (stint.endedAt
                                                                                               - next.beganAt)
                                                                                              / 1_000_000));
                    }
                }
            }
        }
        violations.addAll(history.violations());
        rewound += history.rewound();
    }

    /** Where every entity is at the end, as in {@link OwnershipSimulation#settle}. */
    private Outcome tally() {
        var last = new TreeMap<Integer, Integer>();
        runs.forEach(r -> last.merge(r.node, r.start, Math::max));
        var finals = new TreeMap<Integer, JsonNode>();
        for (var run : runs) {
            if (run.start == last.get(run.node)) {
                run.of("final").forEach(f -> finals.put(run.node, f));
            }
        }
        int created = runs.stream().flatMap(r -> r.of("created").stream()).mapToInt(l -> l.get("entities").size()).sum();
        for (int node = 0; node < plan.sites().size(); node++) {
            if (!last.containsKey(node)) {
                violations.add("There are no records of node " + node);
            } else if (!finals.containsKey(node) && !absent.contains(node)) {
                violations.add("node %d did not write what it held at the end".formatted(node));
            }
        }
        if (created != plan.entities()) {
            violations.add("%d entities were created, and not %d".formatted(created, plan.entities()));
        }
        if (finals.isEmpty()) {
            violations.add("No node wrote what it held at the end, so nobody knows where the entities are");
            return new Outcome(List.copyOf(violations), pauses.size(), unchecked, rewound, Set.of(), created, 0, 0, 0,
                               report(finals));
        }
        if (finals.values().stream().map(f -> f.get("maps").asText()).distinct().count() > 1) {
            violations.add("The nodes' maps differ at the end: " + heights(finals));
        }
        finals.forEach((node, f) -> {
            if (f.get("undecided").asInt() > 0) {
                violations.add("node %d still waited for the log at the end: %s batches".formatted(node,
                                                                                                   f.get("undecided")));
            }
            f.get("outside").forEach(other -> {
                if (finals.containsKey(other.asInt())) {
                    violations.add("node %d still ran an entity in the region of node %s at the end".formatted(node, other));
                }
            });
        });
        var runners = new HashMap<String, List<Integer>>();
        finals.forEach((node, f) -> f.get("running")
                                     .forEach(id -> runners.computeIfAbsent(id.asText(), k -> new ArrayList<>())
                                                           .add(node)));
        var owners = finals.firstEntry().getValue().get("owners");
        var awaited = finals.firstEntry().getValue().get("awaited");
        awaited.fields().forEachRemaining(wait -> {
            if (finals.containsKey(wait.getValue().asInt()) && finals.containsKey(owners.get(wait.getKey()).asInt())) {
                violations.add("The log still waits for the state of %s from node %s at the end".formatted(wait.getKey(),
                                                                                                         wait.getValue()));
            }
        });
        int waiting = 0, gone = 0;
        var known = new HashSet<String>();
        for (var run : runs) {
            for (var line : run.of("created")) {
                for (var each : line.get("entities")) {
                    var id = each.asText();
                    known.add(id);
                    if (plan.lease() > 0) { // the others have taken over from every node that is not there
                        var on = runners.getOrDefault(id, List.of());
                        if (on.size() != 1 || owners.has(id) && owners.get(id).asInt() != on.getFirst()) {
                            violations.add("%s runs on %s, and the maps say %s".formatted(id, on, owners.get(id)));
                        }
                        continue;
                    }
                    List<Integer> expected;
                    if (owners.has(id)) {
                        var owner = owners.get(id).asInt();
                        expected = finals.containsKey(owner) && (!awaited.has(id) || finals.containsKey(awaited.get(id).asInt()))
                                   ? List.of(owner) : List.of();
                        waiting += expected.isEmpty() ? 1 : 0;
                    } else if (run.start == last.get(run.node) && finals.containsKey(run.node)) {
                        expected = List.of(run.node);
                    } else {
                        expected = List.of(); // it never moved, and its creator has stopped since (D6)
                        gone++;
                        if (moved.contains(id)) {
                            violations.add(id + " changed nodes and is in no map");
                        }
                    }
                    var actual = runners.getOrDefault(id, List.of());
                    if (!actual.equals(expected)) {
                        violations.add("%s runs on %s and not on %s".formatted(id, actual, expected));
                    }
                }
            }
        }
        runners.keySet().stream().filter(id -> !known.contains(id)).forEach(id -> violations.add(id + " was never created"));
        return new Outcome(List.copyOf(violations), pauses.size(), unchecked, rewound, Set.copyOf(finals.keySet()), created,
                           runners.size(), waiting, gone, report(finals));
    }

    private static Map<Integer, Long> heights(Map<Integer, JsonNode> finals) {
        var heights = new TreeMap<Integer, Long>();
        finals.forEach((node, f) -> heights.put(node, f.get("height").asLong()));
        return heights;
    }

    /**
     * The times. A group's start runs from the first process's start to the moment the last node's entities moved. A
     * decision and a pause are as in {@link OwnershipSimulation#report}. The traffic is that of all network interfaces
     * but the loopback, where the system tells it.
     */
    private String report(Map<Integer, JsonNode> finals) {
        var text = new StringBuilder();
        var started = runs.stream().mapToLong(r -> r.lines.getFirst().get("at").asLong()).min().orElseThrow();
        runs.stream()
            .filter(r -> r.start == 0)
            .flatMap(r -> r.of("phase").stream())
            .filter(p -> p.get("name").asText().equals("moving"))
            .mapToLong(p -> p.get("at").asLong())
            .max()
            .ifPresent(at -> text.append("group formed in %.1fs%n".formatted((at - started) / 1e9)));
        var decisions = new ArrayList<Long>();
        // while entities moved, on any node
        var from = runs.stream()
                       .flatMap(r -> r.of("phase").stream())
                       .filter(p -> p.get("name").asText().equals("moving"))
                       .mapToLong(p -> p.get("at").asLong())
                       .min();
        var sampled = runs.stream().flatMap(r -> r.of("sample").stream()).mapToLong(l -> l.get("at").asLong()).max();
        var still = runs.stream()
                        .flatMap(r -> r.of("phase").stream())
                        .filter(p -> p.get("name").asText().equals("still"))
                        .mapToLong(p -> p.get("at").asLong())
                        .max();
        var seconds = from.isEmpty() ? 0 : Math.max(0, (still.orElseGet(() -> sampled.orElse(from.getAsLong()))
                                                       - from.getAsLong()) / 1e9);
        for (var run : runs) {
            var samples = run.of("sample");
            if (samples.isEmpty()) {
                continue;
            }
            samples.forEach(s -> s.get("decisions").forEach(d -> decisions.add(d.asLong())));
            var took = samples.stream().mapToDouble(s -> s.get("seconds").asDouble()).sum();
            var ticks = sum(samples, "ticks");
            text.append(("node %d start %d: %.0fs, ticks=%d late by more than 50ms=%.2f%% most=%dms virtual thread late "
            + "at most=%dms cpu: this process %.0f%%, the machine %.0f%%, heap at most=%dMB, network in=%s out=%s%n").formatted(
            run.node, run.start, took, ticks, ticks == 0 ? 0 : 100.0 * sum(samples, "late") / ticks,
            most(samples, "latest"), most(samples, "threadLate"), mean(samples, "cpu"), mean(samples, "machine"),
            most(samples, "heap"), traffic(samples, "in", took), traffic(samples, "out", took)));
        }
        text.append("decisions=%d (%.1f/s) %s%n".formatted(decisions.size(), seconds == 0 ? 0 : decisions.size() / seconds,
                                                           quantiles(decisions, 1)));
        text.append("handovers=%d (%.1f/s) pause %s, unchecked=%d rewound=%d%n".formatted(pauses.size(),
                                                                                         seconds == 0 ? 0 : pauses.size() / seconds,
                                                                                         quantiles(pauses, 1e6),
                                                                                         unchecked, rewound));
        return text.append("nodes there at the end: %s of %d, at heights %s".formatted(finals.keySet(), plan.sites().size(),
                                                                                    heights(finals))).toString();
    }

    private static long sum(List<JsonNode> samples, String field) {
        return samples.stream().mapToLong(s -> s.get(field).asLong()).sum();
    }

    private static long most(List<JsonNode> samples, String field) {
        return samples.stream().mapToLong(s -> s.get(field).asLong()).max().orElse(0);
    }

    private static double mean(List<JsonNode> samples, String field) {
        return samples.stream().filter(s -> !s.get(field).isNull()).mapToDouble(s -> s.get(field).asDouble()).average().orElse(0);
    }

    private static String traffic(List<JsonNode> samples, String field, double seconds) {
        if (samples.stream().anyMatch(s -> s.get(field).isNull())) {
            return "unknown";
        }
        return "%.0fkB/s".formatted(sum(samples, field) / seconds / 1000);
    }

    private static String quantiles(List<Long> values, double unit) {
        if (values.isEmpty()) {
            return "none";
        }
        var sorted = values.stream().mapToLong(Long::longValue).sorted().toArray();
        return Arrays.stream(new double[] { 0.5, 0.95, 0.99 })
                     .mapToObj(q -> "p%.0f=%.0fms".formatted(100 * q, sorted[(int) (sorted.length * q)] / unit))
                     .reduce("", (a, b) -> a + b + " ") + "max=%.0fms".formatted(sorted[sorted.length - 1] / unit);
    }
}
