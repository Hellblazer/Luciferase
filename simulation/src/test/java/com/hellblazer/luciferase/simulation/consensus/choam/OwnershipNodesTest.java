/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Five {@link OwnershipNodeMain}s, each a process of its own, that talk mutual TLS over loopback. One of them is killed
 * while entities cross between the nodes, the others go on without it, and it is started again in the same directory,
 * with the block store and the view votes it had. Then another is suspended until the others have voted it out, and it
 * joins them again while it runs. The others take over what both had, and that of a third, which is killed for good. Each
 * of the two that came back gets regions from the others and runs entities again.
 *
 * @author hal.hildebrand
 */
class OwnershipNodesTest {

    private static final int     NODES       = 5;
    private static final Pattern NOISE       = Pattern.compile("Get key event|block: EXECUTIONS|Publishing: EXECUTIONS|Executing");
    /** A hang guard for each wait: five JVMs share a CI runner's few cores. */
    private static final Duration WITHIN     = Duration.ofSeconds(90);
    private static final Pattern TURNS       = Pattern.compile(
    "\"kind\":\"(opened|over|view|votedOut|phase|committee)\"|\"kind\":\"fill\".*\"regions\":[1-9]");
    private static final Pattern VIEW        = Pattern.compile("\"kind\":\"view\".*\"nodes\":\\[([0-9,]*)]");
    private static final Pattern HANDED_OVER = Pattern.compile("\"kind\":\"begin\".*\"version\":[1-9]");

    /** Kept if the test fails: what the nodes logged is in it. */
    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    private Path                     world;
    private final Map<Integer, Process> processes = new HashMap<>();
    private final Map<Integer, Set<String>> runs    = new HashMap<>();

    @AfterEach
    void endAll() throws InterruptedException {
        processes.values().forEach(Process::destroyForcibly);
        for (var process : processes.values()) {
            process.waitFor();
        }
    }

    @Test
    @Timeout(60)
    void theSlowestPaceThatPrepareIsGivenIsWhatANodesEtherealIsSetTo() throws IOException {
        assertEquals(Duration.ZERO, paceAfter("usual", Map.of()), "no rest unless asked for");
        assertEquals(Duration.ofSeconds(1), paceAfter("resting", Map.of("slowestPace", "1000")));
    }

    @Test
    @Timeout(60)
    void blocksArePassedOnAtTheProducersIntervalUnlessPrepareIsGivenAnother() throws IOException {
        assertEquals(List.of(Duration.ofMillis(250), Duration.ofMillis(250)),
                     gossipAfter("one", Map.of("gossip", "250")));
        assertEquals(List.of(Duration.ofMillis(250), Duration.ofMillis(100)),
                     gossipAfter("two", Map.of("gossip", "250", "broadcast", "100")));
    }

    /**
     * The node is voted out and cannot join again, since nobody answers it. It tries as often as its settings say, and
     * then the check that a running node makes ends it, and says why. The report of the vote throws here, which the node
     * gets past.
     */
    @Test
    @Timeout(60)
    void aNodeThatCannotJoinAgainFailsAfterItsAttemptsAndSaysWhy() throws Exception {
        var home = System.getProperty("user.home");
        System.setProperty("user.home", world.resolve("home").toString());
        var endpoints = IntStream.range(0, 4).mapToObj(i -> EndpointProvider.allocatePort())
                                 .collect(Collectors.joining(","));
        OwnershipNodeMain.prepare(world, new HashMap<>(Map.of("nodes", endpoints)));
        var reported = new AtomicInteger();
        Runnable votedOut = () -> {
            reported.incrementAndGet();
            throw new IllegalStateException("it cannot be written down");
        };
        try (var disk = DiskIdentity.load(WorldPlan.keys(directory(0)), new SecureRandom(), WatchedIdentity.PASSWORD);
             var node = new NetworkNode(WorldPlan.read(world).group(), 0, disk.member(), directory(0), null,
                                        NetworkNode.StartMode.JOIN,
                                        new NetworkNode.Rejoin(2, Duration.ofSeconds(2)),
                                        new LedgerExecutor(directory(0)), members -> {
             }, (from, message) -> {
             }, votedOut, Clock.system())) {
            node.startView();
            assertDoesNotThrow(() -> OwnershipNodeMain.requireUp(node));
            node.comeBack(); // as its view does when the others have told it
            assertThrows(ExecutionException.class, () -> node.failure().get(30, TimeUnit.SECONDS));

            var ended = assertThrows(IllegalStateException.class, () -> OwnershipNodeMain.requireUp(node));
            assertTrue(ended.getMessage().contains("in 2 attempts"), ended.getMessage());
            assertEquals(1, node.votedOutCount(), "voted out once");
            assertEquals(1, reported.get(), "and reported once");
        } finally {
            System.setProperty("user.home", home);
        }
    }

    private Duration paceAfter(String name, Map<String, String> options) throws IOException {
        return parametersAfter(name, options).getProducer().ethereal().getSlowestPace();
    }

    /** The interval of the producer's gossip, and that of the blocks. */
    private List<Duration> gossipAfter(String name, Map<String, String> options) throws IOException {
        var parameters = parametersAfter(name, options);
        return List.of(parameters.getProducer().gossipDuration(), parameters.getGossipDuration());
    }

    /** Prepare a world with these options, and read what a node of it would give its CHOAM. */
    private Parameters.Builder parametersAfter(String name, Map<String, String> options) throws IOException {
        var directory = world.resolve(name);
        var given = new HashMap<>(options);
        given.put("nodes", "a:1,b:2,c:3,d:4");
        OwnershipNodeMain.prepare(directory, given);
        var plan = WorldPlan.read(directory);
        var founding = GroupMember.founding(GroupMember.founders(plan.members(), GroupMember.BIAS), plan.choam(),
                                            plan.nonce());
        return GroupMember.parameters(founding, plan.choam());
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void entitiesCrossBetweenProcessesAndNodesKilledOrVotedOutAreTakenBack() throws Exception {
        var endpoints = IntStream.range(0, NODES).mapToObj(i -> EndpointProvider.allocatePort()).toList();
        OwnershipNodeMain.prepare(world, new HashMap<>(Map.of("nodes", String.join(",", endpoints), "entities", "100",
                                                              "speed", "0.2", "viewGossip", "50", "lease",
                                                              "10000")));
        // the last one first: the others wait for the one that starts the group
        for (int i = NODES - 1; i >= 0; i--) {
            start(i, "form");
        }
        await("the nodes to begin", () -> all(i -> records(i).stream().anyMatch(l -> l.contains("\"moving\""))));
        // a mark that stayed would have the next start that is told to join or to form remove the store
        assertTrue(all(i -> !Files.exists(directory(i).resolve("blocks.unstarted"))), "a started store is marked unstarted");
        await("entities to cross to every node", () -> all(i -> handedOver(records(i)) > 2));

        var killed = NODES - 2;
        processes.get(killed).destroyForcibly().waitFor();
        await("the others to leave it out", () -> all(i -> i == killed || !lastView(i).contains(killed)));
        var before = handedOver(records(0));
        await("entities to go on crossing without it", () -> handedOver(records(0)) > before);

        start(killed, "resume");
        await("the others to take it back", () -> all(i -> lastView(i).contains(killed)));
        await("it to begin again", () -> records(killed, 1).stream().anyMatch(l -> l.contains("\"moving\"")));
        var back = newestCommittee();
        // the others have its regions now, and it runs nothing until it gets some again
        awaitFilled(killed, "it to run entities again", () -> begun(records(killed, 1)) > 2);
        var seen = moves(records(killed, 1));
        var others = handedOver(records(0));
        awaitFilled(killed, "entities to go on crossing with it back",
                    () -> moves(records(killed, 1)) > seen + 2 && handedOver(records(0)) > others + 2);

        // one that the others vote out while it runs: it is suspended until they have left it out, and joins them again
        var silent = killed - 1;
        everySeatHasAKeySince(back);
        signal("STOP", silent);
        try {
            await("the others to leave the silent one out", () -> all(i -> i == silent || !lastView(i).contains(silent)));
            await("the others to take over from it", () -> all(i -> i == silent || ended(silent).stream().allMatch(
            run -> records(i).stream().anyMatch(l -> l.contains("\"over\"") && l.contains(run)))));
        } finally {
            signal("CONT", silent);
        }
        await("it to be told so", () -> records(silent).stream().anyMatch(l -> l.contains("\"votedOut\"")));
        await("the others to take it back from there", () -> all(i -> lastView(i).contains(silent)));
        back = newestCommittee();
        var ran = begun(records(silent));
        awaitFilled(silent, "it to run entities again", () -> begun(records(silent)) > ran + 2);
        var there = moves(records(silent));
        var elsewhere = handedOver(records(0));
        awaitFilled(silent, "entities to go on crossing with it in again",
                    () -> moves(records(silent)) > there + 2 && handedOver(records(0)) > elsewhere + 2);

        var gone = NODES - 1;
        everySeatHasAKeySince(back);
        processes.remove(gone).destroyForcibly().waitFor();
        await("the others to take over from the one that does not come back", () -> all(i -> i == gone || ended(
        gone).stream().allMatch(run -> records(i).stream().anyMatch(l -> l.contains("\"over\"") && l.contains(run)))));
        var without = handedOver(records(0));
        await("entities to go on crossing with it gone", () -> handedOver(records(0)) > without + 2);

        var until = Instant.now().plusSeconds(3).toString();
        for (int i : processes.keySet()) {
            // moved into place, so that no node reads half of it
            var written = Files.writeString(world.resolve("until-" + i), until);
            Files.move(written, directory(i).resolve(OwnershipNodeMain.UNTIL), StandardCopyOption.ATOMIC_MOVE);
        }
        for (var process : processes.entrySet()) {
            assertTrue(process.getValue().waitFor(WITHIN.toSeconds(), TimeUnit.SECONDS),
                       () -> "node " + process.getKey() + " did not end: " + output(process.getKey()));
            assertEquals(0, process.getValue().exitValue(), () -> output(process.getKey()));
        }

        var outcome = RecordCheck.check(WorldPlan.read(world), IntStream.range(0, NODES).mapToObj(this::directory).toList(),
                                        Duration.ofMillis(100), Set.of(gone));
        System.out.println(outcome.report());
        assertEquals(List.of(), outcome.violations(), outcome.report());
        assertEquals(Set.of(0, 1, 2, 3), outcome.finals(), outcome.report());
        assertEquals(100, outcome.running(), outcome.report());
        assertTrue(outcome.handovers() > 10, outcome.report());

        // a node that has been in the world is not started to form one: with its store set aside it would make its
        // entities a second time
        var aside = Files.createDirectory(directory(0).resolve("set-aside"));
        for (var name : List.of("blocks", "blocks.consensus")) {
            Files.move(directory(0).resolve(name), aside.resolve(name));
        }
        start(0, "form", "starts=10");
        assertTrue(processes.get(0).waitFor(WITHIN.toSeconds(), TimeUnit.SECONDS), () -> output(0));
        assertNotEquals(0, processes.get(0).exitValue(), () -> output(0));
        assertFalse(Files.exists(directory(0).resolve("records-1.jsonl")), () -> output(0));
        assertFalse(Files.exists(directory(0).resolve("blocks")), () -> output(0));
        assertTrue(Files.readString(directory(0).resolve("output.log")).contains("has been in this world"),
                   () -> output(0));
    }

    /**
     * Wait for this, and have node 0 asked to get regions for the node until it has asked for some since the node's
     * newest run began. One that is behind with the log when it comes back can lose its lease, and what it was given goes
     * to the others with that run. Its next run has none until somebody asks again.
     */
    private void awaitFilled(int index, String what, BooleanSupplier condition) {
        var request = directory(0).resolve(OwnershipNodeMain.FILL);
        await(what, () -> {
            var asked = at(records(0).stream().filter(l -> l.contains("\"kind\":\"fill\"") && l.contains(
            "\"node\":" + index + ",") && !l.contains("\"regions\":0")));
            if (asked < at(records(index).stream().filter(l -> l.contains("\"kind\":\"opened\"")))
                && !Files.exists(request)) {
                try {
                    Files.move(Files.writeString(world.resolve("fill"), Integer.toString(index)), request,
                               StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return condition.getAsBoolean();
        });
    }

    /** When the last of these was written down. All nodes are on this machine and have one clock. */
    private static long at(Stream<String> records) {
        return records.mapToLong(l -> Long.parseLong(l.replaceAll(".*\"at\":([0-9]+).*", "$1"))).max().orElse(Long.MIN_VALUE);
    }

    private static long begun(List<String> records) {
        return records.stream().filter(l -> l.contains("\"kind\":\"begin\"")).count();
    }

    /**
     * Wait for a committee without a vacant seat ({@link NetworkNode.Seats}) that began after the given one. A node that
     * was away while the committee was chosen has no say in it when it is back, and the four seats tolerate one such: the
     * log would stop with the next node that dies. The next committee is chosen while the present one is in office, so one
     * that was there when the node came back does not do: its successor may have been chosen before.
     */
    private void everySeatHasAKeySince(long height) {
        await("a committee in which every seat has a key, after the one at " + height, () -> all(i -> {
            var newest = committees(i).reduce((a, b) -> b).orElse("");
            return newest.contains("\"vacant\":[]") && height(newest) > height;
        }));
    }

    /** The height at which the newest committee that a node knows of began. */
    private long newestCommittee() {
        return processes.keySet().stream().flatMap(this::committees).mapToLong(OwnershipNodesTest::height).max().orElseThrow();
    }

    private Stream<String> committees(int index) {
        return records(index).stream().filter(l -> l.contains("\"kind\":\"committee\""));
    }

    private static long height(String committee) {
        return Long.parseLong(committee.replaceAll(".*\"height\":([0-9]+).*", "$1"));
    }

    /** The runs that the node had begun by the first call for it, as its records name them. */
    private Set<String> ended(int index) {
        return runs.computeIfAbsent(index, i -> records(i).stream()
                                                          .filter(l -> l.contains("\"kind\":\"opened\""))
                                                          .map(l -> l.replaceAll(".*(\"run\":-?[0-9]+).*", "$1"))
                                                          .collect(Collectors.toSet()));
    }

    /** Send a signal to the process of a node, which this test started. */
    private void signal(String name, int index) throws IOException, InterruptedException {
        var kill = new ProcessBuilder("kill", "-" + name, Long.toString(processes.get(index).pid())).inheritIO().start();
        assertEquals(0, kill.waitFor(), "kill -" + name);
    }

    private void start(int index, String mode, String... more) throws IOException {
        var log = directory(index).resolve("output.log").toFile();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                              "-Xmx384m", "-cp", System.getProperty("java.class.path"),
                                              OwnershipNodeMain.class.getName(), "run", world.toString(),
                                              Integer.toString(index), "mode=" + mode, "settle=45"));
        command.addAll(List.of(more));
        processes.put(index, new ProcessBuilder(command).redirectErrorStream(true)
                                                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                                                        .start());
    }

    private Path directory(int index) {
        return world.resolve("node-" + index);
    }

    private boolean all(Predicate<Integer> each) {
        return IntStream.range(0, NODES).allMatch(each::test);
    }

    /** What the node wrote down in all of its starts, in their order. */
    private List<String> records(int index) {
        var all = new ArrayList<>(records(index, 0));
        all.addAll(records(index, 1));
        return all;
    }

    private List<String> records(int index, int start) {
        var file = directory(index).resolve("records-" + start + ".jsonl");
        try {
            return Files.exists(file) ? Files.readAllLines(file) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long handedOver(List<String> records) {
        return records.stream().filter(l -> HANDED_OVER.matcher(l).find()).count();
    }

    private static long moves(List<String> records) {
        return records.stream().filter(l -> l.contains("\"kind\":\"moved\"")).count();
    }

    private Set<Integer> lastView(int index) {
        var views = new ArrayList<Set<Integer>>();
        for (var line : records(index)) {
            var view = VIEW.matcher(line);
            if (view.find()) {
                views.add(Set.copyOf(Pattern.compile(",").splitAsStream(view.group(1)).map(Integer::valueOf).toList()));
            }
        }
        return views.isEmpty() ? Set.of() : views.getLast();
    }

    private void await(String what, BooleanSupplier condition) {
        assertTrue(Utils.waitForCondition((int) WITHIN.toMillis(), 100, condition::getAsBoolean),
                   () -> "Waited in vain for " + what + ", see " + world + outputs());
    }

    private String outputs() {
        return IntStream.range(0, NODES).mapToObj(i -> "%n--- node %d%n%s".formatted(i, output(i))).reduce("", String::concat);
    }

    /** The end of what the node printed, without what Delos says all the time, and what became of its runs, views, regions and committees. */
    private String output(int index) {
        var file = directory(index).resolve("output.log");
        try {
            var lines = Files.exists(file) ? Files.readAllLines(file) : List.<String>of();
            var told = lines.stream().filter(l -> !NOISE.matcher(l).find()).toList();
            var became = records(index).stream().filter(l -> TURNS.matcher(l).find()).toList();
            return String.join("\n", told.subList(Math.max(0, told.size() - 40), told.size())) + "\n" + String.join(
            "\n", became.subList(Math.max(0, became.size() - 25), became.size()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
