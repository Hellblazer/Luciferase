/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.fasterxml.jackson.databind.JsonNode;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static com.hellblazer.luciferase.simulation.viz.PredatorPreyGridWebSupport.awaitFrame;
import static com.hellblazer.luciferase.simulation.viz.PredatorPreyGridWebSupport.JSON;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 6a (Luciferase-rfxk9.11): the entity frame carries every leaf's entity box and R, read through a real
 * WebSocket client on a dynamic port. The simulation is ticked in the test thread; after each tick the test asks for
 * the frame of that tick (frames carry the tick) and compares it with what the bubbles hold at that moment, which is
 * what the tick hook published.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridFrameTest {

    private static final Pattern EMPTY_ENTRY = Pattern.compile("\\{\"id\":\"[0-9a-f-]+\",\"empty\":true\\}");

    private static float radiusOf(EnhancedBubble bubble) {
        float r = 0f;
        for (var record : bubble.getAllEntityRecords()) {
            r = Math.max(r, record.sensingRadius());
        }
        return r;
    }

    /** Box and R of one bubble's records at one instant, computed by the test from the records themselves. */
    private record Extent(EntityBox box, float r) {
        static Extent of(EnhancedBubble bubble) {
            return new Extent(tightBoxOfLiveRecords(bubble), radiusOf(bubble));
        }
    }

    /** Writes down, when the snapshot phase ends and nothing has moved, every bubble's box and R as its records give them. */
    private static final class AtSnapshot implements PhaseListener {
        private final PredatorPreyGridSimulation sim;
        final Map<UUID, Extent> extents = new HashMap<>();

        AtSnapshot(PredatorPreyGridSimulation sim) {
            this.sim = sim;
        }

        @Override
        public void started(Phase phase) {
            if (phase == Phase.SNAPSHOT) {
                extents.clear();
            }
        }

        @Override
        public void finished(Phase phase) {
            if (phase == Phase.SNAPSHOT) {
                for (var bubble : sim.grid().getAllBubbles()) {
                    extents.put(bubble.id(), Extent.of(bubble));
                }
            }
        }
    }

    private static EntityBox tightBoxOfLiveRecords(EnhancedBubble bubble) {
        var records = bubble.getAllEntityRecords();
        if (records.isEmpty()) {
            return EntityBox.EMPTY;
        }
        var min = new Point3f(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
        var max = new Point3f(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
        for (var r : records) {
            min.x = Math.min(min.x, r.position().x);
            min.y = Math.min(min.y, r.position().y);
            min.z = Math.min(min.z, r.position().z);
            max.x = Math.max(max.x, r.position().x);
            max.y = Math.max(max.y, r.position().y);
            max.z = Math.max(max.z, r.position().z);
        }
        return EntityBox.of(min, max);
    }

    private static Point3f point(JsonNode node) {
        return new Point3f((float) node.get("x").asDouble(), (float) node.get("y").asDouble(),
                           (float) node.get("z").asDouble());
    }

    private static void assertNoNonFiniteNumbers(String frame) {
        assertFalse(frame.contains("Infinity"), "a frame has no infinite number");
        assertFalse(frame.contains("NaN"), "a frame has no NaN");
    }

    /**
     * After every tick the frame lists every leaf once. A leaf whose box is not empty carries the corners of its
     * entityBox() and its R, the largest sensing radius of the entities it holds; an empty box is the marker and no
     * corners. A leaf that a split or collapse made on that tick holds entities and is never marked empty: its box is
     * the tight box of the records it holds.
     */
    @Test
    void everyFrameCarriesEachLeafsBoxAndRAsTheBubblesHoldThemAtThatTick() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server);
            var atSnapshot = new AtSnapshot(sim);
            sim.setPhaseListener(atSnapshot);
            server.start();
            // One connection for the whole test: a connection per tick (45) can fail in the handshake under load.
            try (var stream = new PredatorPreyGridWebSupport.FrameStream(server.port())) {
                var previousLeaves = new HashSet<UUID>();
                for (var bubble : sim.grid().getAllBubbles()) {
                    previousLeaves.add(bubble.id());
                }
                int nonEmptyEntries = 0;
                int newLeafEntries = 0;
                int ticksWithNewLeaves = 0;
                for (int t = 1; t <= 45; t++) {
                    sim.tick();
                    long tick = sim.currentTick();
                    var text = stream.await(f -> f.path("tick").asLong(-1) == tick);
                    assertNoNonFiniteNumbers(text);
                    var frame = JSON.readTree(text);

                    var entries = new HashMap<String, JsonNode>();
                    for (var entry : frame.get("entityBoxes")) {
                        assertNull(entries.put(entry.get("id").asText(), entry), "a leaf is listed once, tick " + tick);
                    }
                    var leaves = new HashSet<UUID>();
                    boolean newLeafThisTick = false;
                    for (var bubble : sim.grid().getAllBubbles()) {
                        leaves.add(bubble.id());
                        var entry = entries.get(bubble.id().toString());
                        assertNotNull(entry, "the frame lists leaf " + bubble.id() + ", tick " + tick);
                        // An older leaf: its box and R as its records gave them at the tick's snapshot. A leaf the topology
                        // phase made: as the records it holds now give them, because nothing moves after that phase.
                        var captured = atSnapshot.extents.get(bubble.id());
                        boolean isNew = !previousLeaves.contains(bubble.id());
                        assertEquals(isNew, captured == null, "a leaf has no snapshot capture exactly when it is new, tick " + tick);
                        var expected = isNew ? Extent.of(bubble) : captured;
                        var box = expected.box();
                        if (isNew) {
                            newLeafThisTick = true;
                            newLeafEntries++;
                        }
                        assertEquals(box.empty(), entry.get("empty").asBoolean(), "empty is the box's, tick " + tick);
                        if (isNew && bubble.entityCount() > 0) {
                            assertFalse(entry.get("empty").asBoolean(), "a populated new leaf is not empty, tick " + tick);
                        }
                        if (box.empty()) {
                            assertFalse(entry.has("min") || entry.has("max") || entry.has("r"),
                                        "an empty box has no corners and no R, tick " + tick);
                        } else {
                            nonEmptyEntries++;
                            assertEquals(box.min(), point(entry.get("min")), "min, tick " + tick);
                            assertEquals(box.max(), point(entry.get("max")), "max, tick " + tick);
                            assertEquals(expected.r(), (float) entry.get("r").asDouble(), 0f, "R, tick " + tick);
                            assertTrue(entry.get("r").asDouble() > 0.0, "the demo's entities sense, tick " + tick);
                        }
                    }
                    assertEquals(leaves.size(), entries.size(), "no leaf that is gone, tick " + tick);
                    if (newLeafThisTick) {
                        ticksWithNewLeaves++;
                    }
                    previousLeaves = leaves;
                }
                assertTrue(sim.splitsSucceeded() >= 1, "the run covers a split");
                assertTrue(ticksWithNewLeaves >= 1 && newLeafEntries >= 1, "and frames of the tick that made the new leaves");
                assertTrue(nonEmptyEntries >= 6 * 45, "most entries were compared: " + nonEmptyEntries);
            } finally {
                server.stop();
            }
        }
    }

    /**
     * An empty bubble is sent as {@code {"id":...,"empty":true}}: no corner numbers, and no frame carries Infinity or NaN.
     * One entity in a world of six leaves leaves five of them empty on every tick.
     */
    @Test
    void anEmptyLeafIsAMarkerWithNoCornerNumbers() throws Exception {
        var lone = new PredatorPreyGridSimulation.Config(11L, 256f, 0, 0, 0.05f, 0, 1, 1_000_000, 1, 1_000_000, 20, 1);
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(lone)) {
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                for (int t = 1; t <= 6; t++) {
                    sim.tick();
                    long tick = sim.currentTick();
                    var text = awaitFrame(server.port(), f -> f.path("tick").asLong(-1) == tick);
                    assertNoNonFiniteNumbers(text);
                    var boxes = text.substring(text.indexOf("\"entityBoxes\""));
                    var empties = EMPTY_ENTRY.matcher(boxes).results().count();
                    assertEquals(5, empties, "five leaves hold nothing, tick " + tick + ": " + boxes);
                    int withCorners = 0;
                    for (var entry : JSON.readTree(text).get("entityBoxes")) {
                        if (!entry.get("empty").asBoolean()) {
                            withCorners++;
                            assertTrue(entry.has("min") && entry.has("max") && entry.has("r"), "tick " + tick);
                        }
                    }
                    assertEquals(1, withCorners, "the leaf with the entity, tick " + tick);
                }
            } finally {
                server.stop();
            }
        }
    }

    /**
     * Before the first tick the leaves hold the spawned entities and the frame published when the demo is wired lists
     * them as populated: no leaf that holds entities is marked empty because no tick has run.
     */
    @Test
    void theFrameBeforeTheFirstTickMarksNoPopulatedLeafEmpty() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                var text = awaitFrame(server.port(), f -> f.has("entityBoxes"));
                assertNoNonFiniteNumbers(text);
                int populated = 0;
                for (var bubble : sim.grid().getAllBubbles()) {
                    if (bubble.entityCount() > 0) {
                        populated++;
                    }
                }
                int nonEmpty = 0;
                for (var entry : JSON.readTree(text).get("entityBoxes")) {
                    if (!entry.get("empty").asBoolean()) {
                        nonEmpty++;
                    }
                }
                assertTrue(populated >= 2, "the spawn fills some leaves: " + populated);
                assertEquals(populated, nonEmpty, "every leaf that holds entities has a box");
            } finally {
                server.stop();
            }
        }
    }

    /** A bubble whose box differs on every read, as a snapshot taken by another thread would make it. R pairs with the box. */
    private static final class ChangingBox extends EnhancedBubble {
        private final AtomicInteger reads = new AtomicInteger();

        ChangingBox(UUID id) {
            super(id, (byte) 10, 10L);
        }

        @Override
        public BoxAndReach boxAndReach() {
            // EMPTY first, then a box with its R: a frame built from two reads would mark the leaf empty and send the box's
            // corners, or send corners it never read, or pair a box with another read's R.
            return reads.getAndIncrement() % 2 == 0 ? BoxAndReach.NONE
                                                     : new BoxAndReach(EntityBox.of(new Point3f(1f, 2f, 3f), new Point3f(4f, 5f, 6f)), 7f);
        }
    }

    /** A bubble whose snapshot has a given R, as the bubble would hold one. */
    private static final class FixedReach extends EnhancedBubble {
        private final BoxAndReach value;

        FixedReach(UUID id, float reach) {
            super(id, (byte) 10, 10L);
            this.value = new BoxAndReach(EntityBox.of(new Point3f(1f, 2f, 3f), new Point3f(4f, 5f, 6f)), reach);
        }

        @Override
        public BoxAndReach boxAndReach() {
            return value;
        }
    }

    /** The frame reads each bubble's box once: empty and corners come from the same value. */
    @Test
    void theBoxOfABubbleIsReadOnceForAFrame() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var bubble = new ChangingBox(UUID.randomUUID())) {
            bubble.addEntity("e1", new Point3f(2f, 3f, 4f), "PREY");
            server.publishTopology(List.of(bubble), Map.of(), Map.of(), Map.of());
            server.start();
            try {
                for (int i = 0; i < 4; i++) {
                    server.publishEntityFrame(i + 1L);
                    long tick = i + 1L;
                    var text = awaitFrame(server.port(), f -> f.path("tick").asLong(-1) == tick);
                    assertNoNonFiniteNumbers(text);
                    var entry = JSON.readTree(text).get("entityBoxes").get(0);
                    if (entry.get("empty").asBoolean()) {
                        assertFalse(entry.has("min"), "tick " + tick);
                    } else {
                        assertEquals(new Point3f(1f, 2f, 3f), point(entry.get("min")), "tick " + tick);
                        assertEquals(new Point3f(4f, 5f, 6f), point(entry.get("max")), "tick " + tick);
                        assertEquals(7f, (float) entry.get("r").asDouble(), 0f, "R is the one read with the box, tick " + tick);
                    }
                }
                assertEquals(4, bubble.reads.get(), "one read per frame");
            } finally {
                server.stop();
            }
        }
    }

    /**
     * An infinite R is not sent as 0, which reads as "senses nothing": the entry has {@code "rUnbounded":true} and no
     * {@code "r"}. A finite R, zero included, is sent as {@code "r"} with no marker. A NaN or negative-infinite R is sent with
     * neither. Luciferase-tdfpz.
     */
    @Test
    void anInfiniteReachIsSentAsAMarkerAndNotAsZeroAndANaNIsNotUnbounded() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var unbounded = new FixedReach(UUID.randomUUID(), Float.POSITIVE_INFINITY);
             var none = new FixedReach(UUID.randomUUID(), 0f);
             var finite = new FixedReach(UUID.randomUUID(), 42f);
             var notANumber = new FixedReach(UUID.randomUUID(), Float.NaN);
             var negativeInfinity = new FixedReach(UUID.randomUUID(), Float.NEGATIVE_INFINITY)) {
            server.publishTopology(List.of(unbounded, none, finite, notANumber, negativeInfinity), Map.of(), Map.of(), Map.of());
            server.start();
            try {
                server.publishEntityFrame(1L);
                var text = awaitFrame(server.port(), f -> f.path("tick").asLong(-1) == 1L);
                assertNoNonFiniteNumbers(text);
                var u = entryOf(text, unbounded);
                assertTrue(u.get("rUnbounded").asBoolean());
                assertFalse(u.has("r"), "no r that could read as 0: " + u);
                var z = entryOf(text, none);
                assertEquals(0f, (float) z.get("r").asDouble(), 0f, "a real zero is still sent as r");
                assertFalse(z.has("rUnbounded"));
                var f = entryOf(text, finite);
                assertEquals(42f, (float) f.get("r").asDouble(), 0f);
                assertFalse(f.has("rUnbounded"));
                // A NaN or negative-infinite R is not a reach, and not "unbounded": the entry has its box and neither field.
                for (var bad : List.of(notANumber, negativeInfinity)) {
                    var e = entryOf(text, bad);
                    assertFalse(e.get("empty").asBoolean());
                    assertTrue(e.has("min") && e.has("max"), "the box is sent: " + e);
                    assertFalse(e.has("r") || e.has("rUnbounded"), "neither r nor the marker: " + e);
                }
            } finally {
                server.stop();
            }
        }
    }

    /** An id with a quote, a backslash or a control character is written as a JSON string, and the frame parses back to it. */
    @Test
    void entityIdsAreEscapedAsJsonStrings() throws Exception {
        var ids = List.of("quote\"id", "back\\slash", "line\nbreak\ttab", "ctrl\u0001char", "plain-id", "unicode-\u00e9-\u4e2d");
        var server = new MultiBubbleVisualizationServer(0);
        try (var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L)) {
            for (int i = 0; i < ids.size(); i++) {
                bubble.addEntity(ids.get(i), new Point3f(1f + i, 2f, 3f), "PREY");
            }
            server.publishTopology(List.of(bubble), Map.of(), Map.of(), Map.of());
            server.start();
            try {
                server.publishEntityFrame(1L);
                var text = awaitFrame(server.port(), f -> f.path("tick").asLong(-1) == 1L);
                var read = new java.util.TreeSet<String>();
                for (var entity : JSON.readTree(text).get("entities")) {
                    read.add(entity.get("id").asText());
                }
                assertEquals(new java.util.TreeSet<>(ids), read, "every id comes back as it was");
                assertFalse(text.contains("\n"), "no raw line break in the frame");
            } finally {
                server.stop();
            }
        }
    }

    private static final float PREY_R = GhostWorld.PREY_RADIUS;
    private static final float PREDATOR_R = 45f;

    private static JsonNode entryOf(String frame, EnhancedBubble bubble) throws Exception {
        for (var entry : JSON.readTree(frame).get("entityBoxes")) {
            if (entry.get("id").asText().equals(bubble.id().toString())) {
                return entry;
            }
        }
        throw new AssertionError("no entry for " + bubble.id());
    }

    private static String frameOf(MultiBubbleVisualizationServer server, long tick) throws Exception {
        return awaitFrame(server.port(), f -> f.path("tick").asLong(-1) == tick);
    }

    /**
     * A predator (R 45) alone in leaf A crosses into leaf B, which holds nothing, on tick k. At the frame of tick k the
     * two stale cases of an older leaf show as they are: B was empty at its snapshot and holds the predator, and is sent
     * as {@code {"empty":true}}; A was emptied by the apply phase and keeps the non-empty box and R=45 of its snapshot.
     * At the next tick's frame both have caught up: A is empty and B has the predator's box.
     */
    @Test
    void anOldLeafEmptiedByTheApplyPhaseKeepsItsBoxAndOneFilledByItIsSentEmptyUntilTheNextSnapshot() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var into = new Vector3f(-face.normalIntoA().x * 20f, -face.normalIntoA().y * 20f, -face.normalIntoA().z * 20f);
            sim.bindBehavior(EntityType.PREDATOR, new GhostWorld.Sensing(PREDATOR_R, PREDATOR_R, into));
            var moving = GhostWorld.place(sim, face.inA(2.5), EntityType.PREDATOR, PREDATOR_R, new Vector3f());
            var a = GhostWorld.ownerOf(sim, moving);
            var b = GhostWorld.leafAt(sim, face.inB(3.0));
            assertNotSame(a, b);
            assertEquals(0, b.entityCount());
            PredatorPreyGridDemo.wire(sim, server);
            var atSnapshot = new AtSnapshot(sim);
            sim.setPhaseListener(atSnapshot);
            server.start();
            try {
                int crossedAt = 0;
                for (int t = 1; t <= 8 && crossedAt == 0; t++) {
                    sim.tick();
                    if (GhostWorld.ownerOf(sim, moving) == b) {
                        crossedAt = t;
                    }
                }
                assertTrue(crossedAt > 1, "the predator crosses into B in the apply phase of a later tick: " + crossedAt);
                assertEquals(0, a.entityCount(), "A was emptied by the apply phase");
                assertEquals(1, b.entityCount(), "and B holds the predator");

                var frame = frameOf(server, crossedAt);
                var atA = atSnapshot.extents.get(a.id());
                assertFalse(atA.box().empty(), "A held the predator at the snapshot");
                var entryA = entryOf(frame, a);
                assertFalse(entryA.get("empty").asBoolean(), "(b) emptied by apply: A keeps its non-empty box");
                assertEquals(atA.box().min(), point(entryA.get("min")));
                assertEquals(atA.box().max(), point(entryA.get("max")));
                assertEquals(PREDATOR_R, (float) entryA.get("r").asDouble(), 0f);
                assertEquals("{\"id\":\"" + b.id() + "\",\"empty\":true}",
                             JSON.writeValueAsString(entryOf(frame, b)).replace(" ", ""),
                             "(a) empty at the snapshot, populated by apply: B is sent as the empty marker");
                assertTrue(frame.contains("\"bubbleId\":\"" + b.id() + "\""), "though its entity is in the frame");

                sim.tick();
                var next = frameOf(server, crossedAt + 1L);
                assertTrue(entryOf(next, a).get("empty").asBoolean(), "A is empty at the next snapshot");
                var entryB = entryOf(next, b);
                assertFalse(entryB.get("empty").asBoolean(), "and B has its box");
                assertEquals(PREDATOR_R, (float) entryB.get("r").asDouble(), 0f);
            } finally {
                server.stop();
            }
        }
    }

    /**
     * A predator (R 45) in leaf A crosses into leaf B, which holds only prey (R 42). At the frame of the tick it crosses,
     * B's R is still 42 and its box is the prey's: both are the snapshot's, which the advert B sent that tick also used.
     * At the next frame B's R is 45 and its box holds the predator.
     */
    @Test
    void aPredatorThatMovesIntoAPreyOnlyLeafDoesNotChangeItsRUntilTheNextSnapshot() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var into = new Vector3f(-face.normalIntoA().x * 20f, -face.normalIntoA().y * 20f, -face.normalIntoA().z * 20f);
            sim.bindBehavior(EntityType.PREDATOR, new GhostWorld.Sensing(PREDATOR_R, PREDATOR_R, into));
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(PREY_R));
            var predator = GhostWorld.place(sim, face.inA(2.5), EntityType.PREDATOR, PREDATOR_R, new Vector3f());
            var prey = GhostWorld.place(sim, face.inB(20.0), EntityType.PREY, PREY_R, new Vector3f());
            var a = GhostWorld.ownerOf(sim, predator);
            var b = GhostWorld.ownerOf(sim, prey);
            assertNotSame(a, b);
            PredatorPreyGridDemo.wire(sim, server);
            var atSnapshot = new AtSnapshot(sim);
            sim.setPhaseListener(atSnapshot);
            server.start();
            try {
                int crossedAt = 0;
                for (int t = 1; t <= 8 && crossedAt == 0; t++) {
                    sim.tick();
                    if (GhostWorld.ownerOf(sim, predator) == b) {
                        crossedAt = t;
                    }
                }
                assertTrue(crossedAt > 1, "the predator crosses into B: " + crossedAt);
                var preyOnly = atSnapshot.extents.get(b.id());
                assertEquals(PREY_R, preyOnly.r(), "B's records at the snapshot were the prey's");

                var entryB = entryOf(frameOf(server, crossedAt), b);
                assertEquals(PREY_R, (float) entryB.get("r").asDouble(), 0f, "B's R is the snapshot's, not the predator's");
                assertEquals(preyOnly.box().min(), point(entryB.get("min")));
                assertEquals(preyOnly.box().max(), point(entryB.get("max")));

                sim.tick();
                var after = entryOf(frameOf(server, crossedAt + 1L), b);
                assertEquals(PREDATOR_R, (float) after.get("r").asDouble(), 0f, "the next snapshot has the predator");
            } finally {
                server.stop();
            }
        }
    }

    /**
     * With no frame published the server builds one itself when a client connects, on its own thread. That frame has the
     * same shape: an {@code entityBoxes} entry for every leaf, and no tick.
     */
    @Test
    void theFrameTheServerBuildsItselfCarriesTheSameBoxEntries() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            for (int t = 0; t < 12; t++) {
                sim.tick();
            }
            var leaves = new ArrayList<>(sim.grid().getAllBubbles());
            server.publishTopology(leaves, Map.of(), Map.of(), Map.of());   // no publishEntityFrame
            server.start();
            try {
                var text = awaitFrame(server.port(), f -> f.has("entityBoxes"));
                assertNoNonFiniteNumbers(text);
                var frame = JSON.readTree(text);
                assertFalse(frame.has("tick"), "an unpublished frame has no tick");
                assertEquals(leaves.size(), frame.get("entityBoxes").size());
                int nonEmpty = 0;
                for (var leaf : leaves) {
                    var entry = entryOf(text, leaf);
                    var box = leaf.entityBox();
                    assertEquals(box.empty(), entry.get("empty").asBoolean());
                    if (!box.empty()) {
                        nonEmpty++;
                        assertEquals(box.min(), point(entry.get("min")));
                        assertEquals(box.max(), point(entry.get("max")));
                        assertEquals(leaf.sensingReach(), (float) entry.get("r").asDouble(), 0f);
                    }
                }
                assertTrue(nonEmpty >= 6, "leaves with boxes: " + nonEmpty);
            } finally {
                server.stop();
            }
        }
    }
}
