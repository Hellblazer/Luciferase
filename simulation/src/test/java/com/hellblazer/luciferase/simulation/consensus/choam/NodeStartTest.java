/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The inputs of a node's start come from the deployment, and what a first start left behind that never got as far as
 * CHOAM is in nobody's way.
 *
 * @author hal.hildebrand
 */
class NodeStartTest {

    @TempDir
    private Path directory;

    @Test
    void theModeHasToBeGiven() {
        for (var options : new Map[] { Map.of(), Map.of("mode", "again"), Map.of("mode", "form", "others-stopped", "1"),
                                       Map.of("others-stopped", "1") }) {
            @SuppressWarnings("unchecked")
            var given = new HashMap<String, String>(options);
            assertThrows(IllegalArgumentException.class, () -> NodeStart.from(given), options.toString());
        }
    }

    @Test
    void theInputsAreTakenFromTheOptions() {
        var options = new HashMap<>(Map.of("mode", "join", "others-stopped", "2", "starts", "5"));
        assertEquals(new NodeStart(NetworkNode.StartMode.JOIN, OptionalInt.of(2)), NodeStart.from(options));
        assertEquals(Map.of("starts", "5"), options, "what is not of the start is left");
        assertEquals(new NodeStart(NetworkNode.StartMode.RESUME, OptionalInt.empty()),
                     NodeStart.from(new HashMap<>(Map.of("mode", "resume"))));
    }

    @Test
    void theStoreOfAStartThatNeverGotToChoamIsRemovedByTheNext() throws IOException {
        for (var mode : new NetworkNode.StartMode[] { NetworkNode.StartMode.FORM, NetworkNode.StartMode.JOIN }) {
            var node = Files.createDirectory(directory.resolve(mode.name()));
            var start = new NodeStart(mode, OptionalInt.empty());
            start.prepare(node);
            makeStore(node); // as the node does, and then it ends

            start.prepare(node);

            assertFalse(Files.exists(node.resolve("blocks")), mode.name());
            assertFalse(Files.exists(node.resolve("blocks.consensus")), mode.name());
            assertTrue(Files.exists(node.resolve("view.votes")), "the votes are kept: " + mode);
        }
    }

    @Test
    void theStoreOfANodeWhoseChoamHasStartedIsLeftAlone() throws IOException {
        var form = new NodeStart(NetworkNode.StartMode.FORM, OptionalInt.empty());
        form.prepare(directory);
        makeStore(directory);
        form.choamStarts(directory);

        form.prepare(directory); // the node refuses it, with the store there
        form.prepare(directory); // and the start after that still does not take it for an unstarted one

        assertTrue(Files.exists(directory.resolve("blocks")));
    }

    @Test
    void aResumeRemovesNothing() throws IOException {
        new NodeStart(NetworkNode.StartMode.FORM, OptionalInt.empty()).prepare(directory);
        makeStore(directory);
        new NodeStart(NetworkNode.StartMode.RESUME, OptionalInt.empty()).prepare(directory);
        assertTrue(Files.exists(directory.resolve("blocks")));
        assertTrue(Files.exists(directory.resolve("blocks.consensus").resolve("keys")));
    }

    private static void makeStore(Path node) throws IOException {
        Files.writeString(node.resolve("blocks"), "store");
        Files.writeString(Files.createDirectories(node.resolve("blocks.consensus")).resolve("keys"), "keys");
        Files.writeString(node.resolve("view.votes"), "votes");
    }
}
