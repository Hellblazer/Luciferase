/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.luciferase.common.time.Clock;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** What one start of a node writes down, a line for each: the milliseconds since the epoch, what it is, and more. */
final class AnimalRecords implements AutoCloseable {

    /** What the last step had. */
    record Counts(long tick, int held, int ran) {
        static final Counts NONE = new Counts(0, 0, 0);
    }

    /**
     * @param born     how many there ever were
     * @param held     how many the nodes have at the end
     * @param missing  those that are on no node, though nothing took them. With a node that died, those can be among them that
     *                 it bore in its last second or two
     * @param returned those that are there, though they were taken. With a node that died, those can be among them that it
     *                 took in its last second or two
     * @param doubled  those that are on two nodes
     */
    record Outcome(int born, int eaten, int starved, int held, Set<String> missing, Set<String> returned, Set<String> doubled) {
        /** Whether nothing is wrong that the death of a node doesn't explain. */
        boolean sound() {
            return held > 0 && missing.isEmpty() && returned.isEmpty() && doubled.isEmpty();
        }
    }

    /** What a dead node did in this time before its last record may be undone. */
    private static final long UNDONE_MILLIS = 3_000;

    private static final String HELD    = "held.txt";
    /** The files that say how far the node has ever come. */
    private static final String JOINED  = "joined";
    private static final String PEOPLED = "peopled";

    private final int         start;
    private final Path        directory;
    private final Clock       clock;
    private final PrintWriter out;

    AnimalRecords(Path directory, Clock clock) throws IOException {
        this.directory = directory;
        this.clock = clock;
        int past = 0;
        while (Files.exists(records(directory, past))) {
            past++;
        }
        start = past;
        // what an earlier start had says nothing about this one
        Files.deleteIfExists(directory.resolve(HELD));
        out = new PrintWriter(Files.newBufferedWriter(records(directory, start)), true);
    }

    private static Path records(Path directory, int start) {
        return directory.resolve("records-" + start + ".txt");
    }

    /** How often the node was started before. */
    int start() {
        return start;
    }

    /**
     * Whether the group knows this node already. A start that did not get as far as {@link #joined()} doesn't count: the
     * next is told the same mode as that one was, and {@link com.hellblazer.luciferase.simulation.consensus.choam.NodeStart#prepare}
     * removes the block store that it made.
     *
     * @param directory the node's; nothing in it is changed
     * @throws IllegalStateException it was stopped before it had made its animals. The others would go on without them, so
     *                               this world cannot be used
     */
    static boolean again(Path directory) {
        if (!Files.exists(directory.resolve(JOINED))) {
            return false;
        }
        if (!Files.exists(directory.resolve(PEOPLED))) {
            throw new IllegalStateException("The node of " + directory + " was stopped before it had made its animals: prepare a new world");
        }
        return true;
    }

    /** The node and all the others have seen each other. */
    void joined() {
        mark(JOINED);
    }

    /** The animals of the node are made. */
    void peopled() {
        mark(PEOPLED);
    }

    private void mark(String file) {
        try {
            Files.writeString(directory.resolve(file), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @throws UncheckedIOException it could not be written: without it a loss could go unseen */
    synchronized void note(String what, Object more) {
        out.println(clock.currentTimeMillis() + " " + what + " " + String.valueOf(more).replaceAll("\\R", " | "));
        if (out.checkError()) {
            throw new UncheckedIOException(new IOException("Cannot write to " + records(directory, start)));
        }
    }

    /** The animals of the node, now that they stand still. */
    void held(Collection<String> ids) {
        try {
            // a check may read it at any moment
            var whole = Files.write(directory.resolve(HELD + ".new"), ids);
            Files.move(whole, directory.resolve(HELD), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The animals move again, so what was held says nothing any more. */
    void moving() {
        try {
            Files.deleteIfExists(directory.resolve(HELD));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized void close() {
        out.close();
    }

    /**
     * @param absent the nodes that died for good. What they wrote is needed all the same
     * @param first  the animals of the save that the world began from; none if it was a new one
     * @throws IOException the records of a node, or what it holds, are not there
     */
    static Outcome check(Path world, int nodes, Set<Integer> absent, Set<String> first) throws IOException {
        var born = new HashSet<>(first);
        var eaten = new HashSet<String>();
        var starved = new HashSet<String>();
        var undone = new HashSet<String>();
        for (int i = 0; i < nodes; i++) {
            var node = AnimalPlan.node(world, i);
            if (!Files.exists(records(node, 0))) {
                throw new NoSuchFileException(records(node, 0).toString(), null, "its animals would not be missed");
            }
            for (int start = 0; Files.exists(records(node, start)); start++) {
                var lines = Files.readAllLines(records(node, start)).stream().map(l -> l.split(" ", 3)).filter(l -> l.length == 3).toList();
                boolean last = !Files.exists(records(node, start + 1));
                long end = lines.isEmpty() || last && !absent.contains(i) ? Long.MAX_VALUE : Long.parseLong(lines.getLast()[0]);
                for (var line : lines) {
                    var into = switch (line[1]) {
                        case "born" -> born;
                        case "eaten" -> eaten;
                        case "starved" -> starved;
                        default -> null;
                    };
                    if (into != null) {
                        into.add(line[2]);
                        if (Long.parseLong(line[0]) > end - UNDONE_MILLIS) {
                            undone.add(line[2]);
                        }
                    }
                }
            }
        }
        Map<String, Integer> held = new HashMap<>();
        var doubled = new TreeSet<String>();
        for (int i = 0; i < nodes; i++) {
            if (!absent.contains(i)) {
                for (var id : Files.readAllLines(AnimalPlan.node(world, i).resolve(HELD))) {
                    if (held.put(id, i) != null) {
                        doubled.add(id);
                    }
                }
            }
        }
        var missing = new TreeSet<>(born);
        List.of(eaten, starved, undone, held.keySet()).forEach(missing::removeAll);
        var returned = new TreeSet<>(held.keySet());
        returned.removeIf(id -> undone.contains(id) || born.contains(id) && !eaten.contains(id) && !starved.contains(id));
        return new Outcome(born.size(), eaten.size(), starved.size(), held.size(), missing, returned, doubled);
    }
}
