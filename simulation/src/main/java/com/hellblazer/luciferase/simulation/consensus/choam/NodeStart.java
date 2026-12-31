/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.OptionalInt;

/**
 * What the deployment says of one start of a node's process: the {@link NetworkNode.StartMode}, and whether the others
 * are stopped too. A node works neither of them out. It cannot tell from its directory whether the others run.
 * <p>
 * A node makes its block store before CHOAM starts on it, and it can end in between, for want of the others. Such a store
 * holds nothing, and it is in the way of the next start, which is told to form or to join as the first was. So the store
 * is marked as not yet started when it is made, and the next such start removes it: {@link #prepare} before the node is
 * made, {@link #choamStarts} before CHOAM is started.
 *
 * @param mode          which start this is
 * @param othersStopped if the whole group was stopped: the index in the plan of the node that starts the view again, the
 *                      same on every node
 * @author hal.hildebrand
 */
public record NodeStart(NetworkNode.StartMode mode, OptionalInt othersStopped) {

    /** The file in a node's directory that says that CHOAM has not yet started on the store there. */
    private static final String UNSTARTED = NetworkNode.BLOCKS + ".unstarted";

    /**
     * Take {@code mode=form|join|resume} and {@code others-stopped=INDEX} out of the options. To be called before anything
     * is made in the node's directory, so that a start that is refused leaves it as it was.
     *
     * @param planned how many nodes the plan has
     * @throws IllegalArgumentException no mode is given, or what is given makes no sense
     */
    public static NodeStart from(Map<String, String> options, int planned) {
        var given = options.remove("mode");
        var mode = switch (given) {
            case "form" -> NetworkNode.StartMode.FORM;
            case "join" -> NetworkNode.StartMode.JOIN;
            case "resume" -> NetworkNode.StartMode.RESUME;
            case null, default -> throw new IllegalArgumentException(
            "mode=form, mode=join or mode=resume has to be given, not mode=" + given);
        };
        var stopped = options.remove("others-stopped");
        if (stopped != null && mode == NetworkNode.StartMode.FORM) {
            throw new IllegalArgumentException("A node that forms a new world has no stopped others");
        }
        var starts = stopped == null ? OptionalInt.empty() : OptionalInt.of(Integer.parseInt(stopped));
        if (starts.isPresent() && (starts.getAsInt() < 0 || starts.getAsInt() >= planned)) {
            throw new IllegalArgumentException(
            "others-stopped=" + stopped + " names no node of the " + planned + " in the plan");
        }
        return new NodeStart(mode, starts);
    }

    /**
     * Whether a view with so many of the plan's nodes is one to go on from. After a stop of the whole group the node that
     * is named to start the view has one of its own until the others join it, and with different nodes named there is
     * more than one. No two views can each hold more than half of the plan. A node of a group that runs joins the one view
     * there is.
     */
    public boolean goesOnFrom(int seen, int planned) {
        return othersStopped.isEmpty() || 2 * seen > planned;
    }

    /** What to add to the failure of a node that had no view to go on from; empty if the one it had was one. */
    public String noViewBecause(int seen, int planned) {
        if (goesOnFrom(seen, planned)) {
            return "";
        }
        return ": told that all nodes had stopped and that node " + othersStopped.getAsInt()
               + " starts the view again, and its view has " + seen + " of the " + planned
               + " nodes, where more than half are needed. Was every node told the same others-stopped?";
    }

    /**
     * To be called before the node's {@link NetworkNode} is made, by the one process that runs the node.
     *
     * @param directory the node's
     */
    public void prepare(Path directory) {
        if (mode == NetworkNode.StartMode.RESUME) {
            return;
        }
        var mark = directory.resolve(UNSTARTED);
        var store = directory.resolve(NetworkNode.BLOCKS);
        var keys = directory.resolve(NetworkNode.BLOCKS + ".consensus");
        try {
            if (Files.exists(mark)) {
                Files.deleteIfExists(store);
                delete(keys);
            } else if (!Files.exists(store) && !Files.exists(keys)) {
                // a store that is there without the mark is one that CHOAM has worked on: it is not to be removed
                Files.writeString(mark, "");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare the store in " + directory, e);
        }
    }

    /**
     * To be called right before CHOAM is started: from then on the store may hold blocks, and no start removes it.
     *
     * @param directory the node's
     */
    public void choamStarts(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve(UNSTARTED));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot mark the store in " + directory + " as started", e);
        }
    }

    /** Start the node's view as this start calls for. */
    public void startView(NetworkNode node) {
        othersStopped.ifPresentOrElse(node::startViewAfterFullStop, node::startView);
    }

    private static void delete(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
