/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.simulation.animals.AnimalNodeMain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a node of {@link AnimalNodeMain} is started again, with five of them, each a process of its own: on its own while
 * the others run, after its store was set aside, after a first start that did not get far, and with all the others after
 * the whole group was stopped.
 *
 * @author hal.hildebrand
 */
class AnimalNodeStartsTest {

    private static final int      NODES  = 5;
    /** A hang guard for each wait: five JVMs share a CI runner's few cores. */
    private static final Duration WITHIN = Duration.ofSeconds(90);
    private static final Pattern  VIEW   = Pattern.compile(" view \\[([0-9, ]*)]$");

    /** Kept if the test fails: what the nodes logged is in it. */
    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    private Path                       world;
    private final Map<Integer, Process> processes = new HashMap<>();
    /** How often each node has been started, so that what an earlier start wrote down is not taken for this one's. */
    private final Map<Integer, Integer> starts    = new HashMap<>();

    @AfterEach
    void endAll() throws InterruptedException {
        processes.values().forEach(Process::destroyForcibly);
        for (var process : processes.values()) {
            process.waitFor();
        }
    }

    /** The node makes its store, and then waits in vain for the others. It is told the same again, as the first time. */
    @Test
    @Timeout(120)
    void aFirstStartThatEndedBeforeTheLogCanBeMadeAgain() throws Exception {
        prepare();
        for (int start = 0; start < 2; start++) {
            start(1, "mode=form", "starts=3");
            assertTrue(processes.get(1).waitFor(WITHIN.toSeconds(), TimeUnit.SECONDS), "it gives up");
            var failed = records(1, start).stream().filter(l -> l.contains(" failed ")).collect(Collectors.joining());
            assertTrue(failed.contains("Not view"), "start " + start + " gave up for want of the others: " + failed);
        }
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void theFirstNodeStartedAgainIsBackInTheGroupThatRuns() throws Exception {
        begin();
        stop(0);
        await("the others to leave it out", () -> others(0).allMatch(i -> !lastView(i).contains(0)));

        start(0, "mode=resume");

        await("the others to take it back", () -> others(0).allMatch(i -> lastView(i).contains(0)));
        await("it to move again", () -> reached(0, "moving"));
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void aNodeStartedAgainWhileTheFirstIsDownIsBackInTheGroupThatRuns() throws Exception {
        begin();
        stop(3);
        await("the others to leave it out", () -> others(3).allMatch(i -> !lastView(i).contains(3)));
        stop(0);
        await("the others to leave the first out", () -> Set.of(1, 2, 4).stream()
                                                            .allMatch(i -> !lastView(i).contains(0)));

        start(3, "mode=resume");

        await("the others to take it back", () -> Set.of(1, 2, 4).stream().allMatch(i -> lastView(i).contains(3)));
        await("it to see them", () -> lastView(3).containsAll(Set.of(1, 2, 4)));
    }

    /** What the operator does with a node that is too far behind (Delos, DISASTER_RECOVERY.md S-01). */
    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void aNodeWhoseStoreWasSetAsideJoins() throws Exception {
        begin();
        stop(2);
        await("the others to leave it out", () -> others(2).allMatch(i -> !lastView(i).contains(2)));
        setStoreAside(2);

        start(2, "mode=join");

        await("the others to take it back", () -> others(2).allMatch(i -> lastView(i).contains(2)));
        await("it to move again", () -> reached(2, "moving"));
    }

    /** The first node of the plan, which started the group, has no store: another starts the view. */
    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void aGroupThatStoppedCompletelyStartsAgainWithoutTheFirstNodesStore() throws Exception {
        begin();
        for (int i = 0; i < NODES; i++) {
            stop(i);
        }
        setStoreAside(0);

        start(0, "mode=join", "others-stopped=1");
        for (int i = 1; i < NODES; i++) {
            start(i, "mode=resume", "others-stopped=1");
        }

        await("every node to have the log running", () -> all().allMatch(i -> reached(i, "active")));
        await("every node to move again", () -> all().allMatch(i -> reached(i, "moving")));
    }

    /**
     * Told different nodes to start the view again, each of the two starts a view of its own, which holds it and no more
     * than it. Neither is the group's, and neither node may go on from it.
     */
    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void nodesToldDifferentStartersOfTheViewAfterAFullStopGoNoFurther() throws Exception {
        begin();
        for (int i = 0; i < NODES; i++) {
            stop(i);
        }

        start(0, "mode=resume", "others-stopped=0", "starts=10");
        start(1, "mode=resume", "others-stopped=1", "starts=10");

        for (int i = 0; i < 2; i++) {
            assertTrue(processes.get(i).waitFor(WITHIN.toSeconds(), TimeUnit.SECONDS), "node " + i + " gives up");
            var written = String.join("\n", newest(i));
            assertFalse(reached(i, "view"), "node " + i + " went on from a view of itself alone: " + written);
            assertTrue(written.contains("node " + i + " starts the view again"), written);
            assertTrue(written.contains("1 of the 5 nodes"), written);
        }
    }

    /** A start that cannot be is refused before anything in the node's directory is made, deleted or opened. */
    @Test
    @Timeout(120)
    void aStartThatCannotBeIsRefusedBeforeAnythingIsTouched() throws Exception {
        prepare();
        // as a node that has been in this world left it, with what it held when it stood still
        for (var left : List.of("joined", "peopled", "held.txt")) {
            Files.writeString(node(1).resolve(left), "");
        }

        refused(1, "Told to form a new world, and node 1 has been in this one", "mode=form");
        refused(1, "others-stopped=5 names no node of the 5 in the plan", "mode=join", "others-stopped=5");
    }

    private void refused(int index, String why, String... options) throws Exception {
        var before = filesOf(index);

        start(index, options);

        assertTrue(processes.get(index).waitFor(WITHIN.toSeconds(), TimeUnit.SECONDS), "it gives up: " + why);
        assertNotEquals(0, processes.get(index).exitValue(), why);
        var printed = Files.readString(node(index).resolve("output.log"));
        assertTrue(printed.contains(why), printed);
        assertEquals(before, filesOf(index), "nothing was made or deleted: " + why);
    }

    /** What is in the node's directory, but for what the process printed. */
    private Set<String> filesOf(int index) throws IOException {
        try (var files = Files.list(node(index))) {
            return files.map(f -> f.getFileName().toString()).filter(n -> !n.equals("output.log"))
                        .collect(Collectors.toSet());
        }
    }

    private void prepare() throws Exception {
        var endpoints = IntStream.range(0, NODES).mapToObj(i -> EndpointProvider.allocatePort())
                                 .collect(Collectors.joining(","));
        AnimalNodeMain.main(new String[] { "prepare", world.toString(), "nodes=" + endpoints, "prey=5",
                                           "scattered=20", "hunters=2" });
    }

    /** A group of all nodes, whose animals move. */
    private void begin() throws Exception {
        prepare();
        // the last one first: the others wait for the one that starts the group
        for (int i = NODES - 1; i >= 0; i--) {
            start(i, "mode=form");
        }
        await("the nodes to begin", () -> all().allMatch(i -> reached(i, "moving")));
        // a mark that stayed would have the next start that is told to join or to form remove the store
        all().forEach(i -> assertFalse(Files.exists(node(i).resolve("blocks.unstarted")),
                                       "node " + i + " has started CHOAM on a store still marked as unstarted"));
    }

    private void start(int index, String... options) throws IOException {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                              "-Xmx384m", "-cp", System.getProperty("java.class.path"),
                                              AnimalNodeMain.class.getName(), "run", world.toString(),
                                              Integer.toString(index)));
        command.addAll(List.of(options));
        processes.put(index, new ProcessBuilder(command).redirectErrorStream(true)
                                                       .redirectOutput(ProcessBuilder.Redirect.appendTo(
                                                       node(index).resolve("output.log").toFile()))
                                                       .start());
        starts.merge(index, 1, Integer::sum);
    }

    /** As the operator stops a node: with a TERM. */
    private void stop(int index) throws InterruptedException {
        var process = processes.remove(index);
        process.destroy();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "node " + index + " did not end on TERM");
    }

    private void setStoreAside(int index) throws IOException {
        var aside = Files.createDirectory(node(index).resolve("set-aside"));
        for (var name : List.of("blocks", "blocks.consensus")) {
            Files.move(node(index).resolve(name), aside.resolve(name));
        }
    }

    private Path node(int index) {
        return world.resolve("node-" + index);
    }

    private static java.util.stream.Stream<Integer> all() {
        return IntStream.range(0, NODES).boxed();
    }

    private static java.util.stream.Stream<Integer> others(int index) {
        return all().filter(i -> i != index);
    }

    private List<String> records(int index, int start) {
        var file = node(index).resolve("records-" + start + ".txt");
        try {
            return Files.exists(file) ? Files.readAllLines(file) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What the node has written down since it was last started. */
    private List<String> newest(int index) {
        return records(index, starts.getOrDefault(index, 0) - 1);
    }

    private boolean reached(int index, String phase) {
        return newest(index).stream().anyMatch(l -> l.endsWith(" phase " + phase));
    }

    /** The members of the last view that the node's newest start wrote down. */
    private Set<Integer> lastView(int index) {
        var lines = newest(index);
        for (int i = lines.size() - 1; i >= 0; i--) {
            var view = VIEW.matcher(lines.get(i));
            if (view.find()) {
                return Pattern.compile(", ").splitAsStream(view.group(1)).map(Integer::valueOf)
                              .collect(Collectors.toSet());
            }
        }
        return Set.of();
    }

    private void await(String what, BooleanSupplier condition) {
        assertTrue(Utils.waitForCondition((int) WITHIN.toMillis(), 100, condition::getAsBoolean),
                   () -> "Waited in vain for " + what + ", see " + world + all().map(this::told)
                                                                               .collect(Collectors.joining()));
    }

    /** The end of what the node wrote down and printed. */
    private String told(int index) {
        var output = node(index).resolve("output.log");
        try {
            var lines = Files.exists(output) ? Files.readAllLines(output) : List.<String>of();
            var failures = lines.stream().filter(l -> l.contains("ERROR") || l.contains("Exception")).limit(8).toList();
            var records = newest(index).stream().filter(l -> !l.contains(" born ") && !l.contains(" sample ")).toList();
            return "%n--- node %d%n%s%n%s".formatted(index, String.join("\n", failures), String.join(
            "\n", records.subList(Math.max(0, records.size() - 8), records.size())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
