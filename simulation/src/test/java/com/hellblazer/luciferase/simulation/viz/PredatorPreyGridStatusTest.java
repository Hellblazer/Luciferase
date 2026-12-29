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
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.TetPointDistance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.hellblazer.luciferase.simulation.viz.PredatorPreyGridWebSupport.JSON;
import static com.hellblazer.luciferase.simulation.viz.PredatorPreyGridWebSupport.get;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 6a (Luciferase-rfxk9.11): the demo's status ({@code GET /api/status}) holds the Day 2 counters of RDR-024
 * (per bubble: ghosts held, ghosts sent, splits refused by the clearance check, entity box volume) and the counters of
 * steps 2 to 3b, and the served page has the reach toggle, off by default.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridStatusTest {

    private static final float R = GhostWorld.PREY_RADIUS;

    private static JsonNode status(MultiBubbleVisualizationServer server) throws Exception {
        var response = get(server.port(), "/api/status");
        assertEquals(200, response.statusCode(), response.body());
        assertFalse(response.body().contains("Infinity") || response.body().contains("NaN"), response.body());
        return JSON.readTree(response.body());
    }

    private static double volume(com.hellblazer.luciferase.simulation.ghost.EntityBox box) {
        if (box.empty()) {
            return 0.0;
        }
        return (double) (box.max().x - box.min().x) * (box.max().y - box.min().y) * (box.max().z - box.min().z);
    }

    /** Before the first tick there is no status: the page and a caller get a 404, not an empty object. */
    @Test
    void thereIsNoStatusUntilATickPublishesOne() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            assertEquals(404, get(server.port(), "/api/status").statusCode());
        } finally {
            server.stop();
        }
    }

    /**
     * After a run with splits, ghosts and a box in every leaf, each leaf's entry holds the simulation's own numbers: the
     * ghosts it held and sent in the last tick, the box volume of its entityBox(), and its refusals by the clearance check.
     */
    @Test
    void statusHoldsEachLeafsDay2CountersAsTheSimulationReportsThem() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = GhostWorld.exchanging(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                for (int t = 0; t < 30; t++) {
                    sim.tick();
                }
                var status = status(server);
                assertEquals(30, status.get("tick").asLong());
                assertEquals(sim.grid().getBubbleCount(), status.get("bubbles").size());
                long held = 0;
                long sent = 0;
                int withVolume = 0;
                for (var entry : status.get("bubbles")) {
                    var bubble = sim.grid().getBubbleById(java.util.UUID.fromString(entry.get("id").asText()));
                    assertNotNull(bubble, "a leaf of the grid");
                    assertEquals(sim.ghostsHeld(bubble.id()), entry.get("ghostsHeld").asInt());
                    assertEquals(sim.ghostsSent(bubble.id()), entry.get("ghostsSent").asInt());
                    assertEquals(sim.splitsRefusedByClearance(bubble.id()), entry.get("splitsRefusedByClearance").asLong());
                    assertEquals(volume(bubble.entityBox()), entry.get("entityBoxVolume").asDouble(),
                                 1e-6 * Math.max(1.0, volume(bubble.entityBox())));
                    assertEquals(bubble.entityBox().empty(), entry.get("entityBoxEmpty").asBoolean());
                    held += entry.get("ghostsHeld").asInt();
                    sent += entry.get("ghostsSent").asInt();
                    if (entry.get("entityBoxVolume").asDouble() > 0.0) {
                        withVolume++;
                    }
                }
                assertTrue(held > 0 && sent > 0, "the run exchanged ghosts: held " + held + ", sent " + sent);
                assertTrue(withVolume >= 6, "boxes have volume: " + withVolume);
                assertEquals(0L, status.get("movesRefusedNonFinite").asLong());
                assertEquals(0L, status.get("slackBeyondClearance").asLong());
                assertEquals(0L, status.get("advertsFromNonCandidates").asLong());
            } finally {
                server.stop();
            }
        }
    }

    /**
     * A crowded leaf in a world too small to split it is refused by the clearance check at every topology check. The
     * status gives that per leaf (cumulative, and for the last tick), as a total, and says what one count is.
     */
    @Test
    void statusCountsSplitsRefusedByTheClearanceCheckPerLeafPerTickAndInTotal() throws Exception {
        var crowded = new PredatorPreyGridSimulation.Config(7L, 128f, 1, 80, 0.01f, 0, 0, 40, 16, 10, 20, 1);
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(crowded)) {
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                int refusedTicks = 0;
                long previousTotal = 0;
                for (int t = 1; t <= 30; t++) {
                    sim.tick();
                    var status = status(server);
                    long total = sim.splitsRefusedByClearance();
                    assertEquals(total, status.get("splitsRefusedByClearance").get("total").asLong(), "tick " + t);
                    assertEquals(total - previousTotal, status.get("splitsRefusedByClearance").get("thisTick").asLong(),
                                 "tick " + t);
                    long perLeaf = 0;
                    long perLeafThisTick = 0;
                    for (var entry : status.get("bubbles")) {
                        var id = java.util.UUID.fromString(entry.get("id").asText());
                        assertEquals(sim.splitsRefusedByClearance(id), entry.get("splitsRefusedByClearance").asLong());
                        perLeaf += entry.get("splitsRefusedByClearance").asLong();
                        perLeafThisTick += entry.get("splitsRefusedByClearanceThisTick").asLong();
                    }
                    assertEquals(total, perLeaf, "the leaves' counts add to the total, tick " + t);
                    assertEquals(total - previousTotal, perLeafThisTick, "and so do their counts for this tick, tick " + t);
                    if (total > previousTotal) {
                        refusedTicks++;
                        assertEquals(0, t % crowded.topologyCheckInterval(), "a refusal happens at a topology check only");
                    }
                    previousTotal = total;
                    var unit = status.get("splitsRefusedByClearance").get("unit").asText();
                    assertTrue(unit.contains("leaf") && unit.contains("topology check"), unit);
                    assertEquals(crowded.topologyCheckInterval(), status.get("topologyCheckInterval").asInt());
                }
                assertTrue(refusedTicks >= 1, "a check refused the crowded leaf: " + refusedTicks);
            } finally {
                server.stop();
            }
        }
    }

    /** Gives {@code victim} a NaN velocity from tick 3. */
    private record Poison(EntityBehavior delegate, String victim) implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            if (perception.entityId().equals(victim) && perception.tick() >= 3) {
                return new Vector3f(Float.NaN, 0f, 0f);
            }
            return delegate.computeVelocity(perception, velocity, deltaTime);
        }

        @Override
        public float getAoiRadius() {
            return delegate.getAoiRadius();
        }

        @Override
        public float getMaxSpeed() {
            return delegate.getMaxSpeed();
        }

        @Override
        public float sensingRadius() {
            return delegate.sensingRadius();
        }
    }

    /** A refused non-finite move is in the status as the simulation counts it, and no other counter moves. */
    @Test
    void statusHoldsTheNonFiniteRefusalCounter() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            String victim = sim.grid().getAllBubbles().stream().flatMap(b -> b.getAllEntityRecords().stream())
                               .filter(r -> r.type() == EntityType.PREY).map(r -> r.id()).sorted().findFirst().orElseThrow();
            sim.bindBehavior(EntityType.PREY, new Poison(sim.behaviorFor(EntityType.PREY), victim));
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                for (int t = 0; t < 8; t++) {
                    sim.tick();
                }
                assertEquals(6L, sim.movesRefusedNonFinite(), "ticks 3 to 8 refuse the victim's move");
                var status = status(server);
                assertEquals(6L, status.get("movesRefusedNonFinite").asLong());
                assertEquals(0L, status.get("slackBeyondClearance").asLong());
                assertEquals(0L, status.get("advertsFromNonCandidates").asLong());
            } finally {
                server.stop();
            }
        }
    }

    /** An entity lying past the clearance bound is counted once by the simulation and appears once in the status. */
    @Test
    void statusHoldsTheSlackBeyondClearanceCounter() throws Exception {
        var world128 = new PredatorPreyGridSimulation.Config(1L, 128f, 0, 0, 0.05f, 0, 0, 100_000, 10, 10, 20, 1);
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = GhostWorld.exchanging(world128)) {
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R));
            var keys = GhostWorld.leafKeys(sim);
            var b = sim.grid().getBubble(keys.get(0));
            var leaf = GhostWorld.tet(keys.get(0));
            Point3f far = null;
            for (int i = 1; i < 16 && far == null; i++) {
                for (int j = 1; j < 16 && far == null; j++) {
                    for (int k = 1; k < 16 && far == null; k++) {
                        var p = new Point3f(i * 8f, j * 8f, k * 8f);
                        if (TetPointDistance.distance(leaf, p.x, p.y, p.z) >= 40.0) {
                            far = p;
                        }
                    }
                }
            }
            assertNotNull(far);
            GhostWorld.placeIn(sim, b, far, EntityType.PREY, R, new Vector3f());
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            try {
                sim.tick();
                assertEquals(1L, sim.slackBeyondClearance());
                var status = status(server);
                assertEquals(1L, status.get("slackBeyondClearance").asLong());
                assertEquals(0L, status.get("movesRefusedNonFinite").asLong());
                assertEquals(0L, status.get("advertsFromNonCandidates").asLong());
            } finally {
                server.stop();
            }
        }
    }

    /**
     * A leaf that was refused by the clearance check and is then removed by a collapse loses its count at the next
     * topology check: the status lists the leaves of the grid and the counts do not outlive them.
     */
    @Test
    void aLeafsRefusalCountGoesWhenTheLeafIsRemoved() {
        // A world of 256: the base leaves (edge 256) split into children (edge 128, clearance 73.9 above R_max 45), and a
        // crowded child cannot split again (edge 64, clearance 36.95). Two refinement levels are allowed, so it is refused.
        var crowded = new PredatorPreyGridSimulation.Config(7L, 256f, 1, 200, 0.01f, 0, 0, 40, 16, 10, 20, 2);
        try (var sim = new PredatorPreyGridSimulation(crowded)) {
            com.hellblazer.luciferase.simulation.bubble.EnhancedBubble refused = null;
            for (int t = 1; t <= 80 && refused == null; t++) {
                sim.tick();
                for (var bubble : sim.grid().getAllBubbles()) {
                    if (sim.splitsRefusedByClearance(bubble.id()) > 0) {
                        refused = bubble;
                    }
                }
            }
            assertNotNull(refused, "a crowded child was refused");
            assertTrue(sim.splitsSucceeded() >= 1);
            var id = refused.id();
            var result = sim.executor().execute(new com.hellblazer.luciferase.simulation.topology.CollapseProposal(
                java.util.UUID.randomUUID(), id, com.hellblazer.delos.cryptography.DigestAlgorithm.DEFAULT.getOrigin(), 1L));
            assertTrue(result.success(), "the collapse of its sibling set: " + result.message());
            assertNull(sim.grid().getBubbleById(id), "the leaf is gone");
            assertTrue(sim.splitsRefusedByClearance(id) > 0, "its count stays until the next topology check");
            for (int t = 0; t < crowded.topologyCheckInterval(); t++) {
                sim.tick();
            }
            assertEquals(0L, sim.splitsRefusedByClearance(id), "and is gone after it");
        }
    }

    private static final Pattern REACH_TOGGLE = Pattern.compile("<input[^>]*\\bid=\"toggle-reach\"[^>]*>");

    /** The served page has a reach toggle that is off by default and says reach is an explanation, not the ghost set. */
    @Test
    void theServedPageHasTheReachToggleOffByDefault() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var page = get(server.port(), "/predator-prey-grid.html");
            assertEquals(200, page.statusCode());
            var html = page.body();
            var toggle = REACH_TOGGLE.matcher(html);
            assertTrue(toggle.find(), "an input with id toggle-reach");
            assertTrue(toggle.group().contains("type=\"checkbox\""), toggle.group());
            assertFalse(toggle.group().contains("checked"), "off by default: " + toggle.group());
            assertTrue(toggle.group().contains("autocomplete=\"off\""), "a browser does not restore its state: " + toggle.group());
            assertFalse(REACH_TOGGLE.matcher(html).results().count() > 1, "one toggle");
            var label = html.substring(html.lastIndexOf("<label", toggle.start()), html.indexOf("</label>", toggle.end()));
            assertTrue(label.toLowerCase().contains("explanation") && label.toLowerCase().contains("not the ghost set"), label);

            var script = get(server.port(), "/predator-prey-grid.js");
            assertEquals(200, script.statusCode());
            assertTrue(script.body().contains("entityBoxes"), "the page reads the frame's boxes");
            assertTrue(script.body().contains("toggle-reach"), "and wires the toggle");
            assertFalse(Pattern.compile("\\bimport\\s[^;]*from\\s*['\"]https?:").matcher(script.body()).find(),
                        "the page imports nothing from the network by itself (Three.js comes through the import map)");
            assertFalse(Pattern.compile("(?m)^\\s*import\\b").matcher(get(server.port(), "/predator-prey-grid-boxes.js").body()).find(),
                        "the pure module imports nothing");
            var boxes = get(server.port(), "/predator-prey-grid-boxes.js");
            assertEquals(200, boxes.statusCode());
            assertTrue(boxes.body().contains("export function boxPlacement"), "the pure functions are served");
        } finally {
            server.stop();
        }
    }

    private static final Pattern BOX_TOGGLE = Pattern.compile("<input[^>]*\\bid=\"toggle-boxes\"[^>]*>");

    /** The served page has one "Show boxes" checkbox, checked, and hands it to what draws the boxes and outlines. */
    @Test
    void theServedPageHasTheShowBoxesToggleOnByDefault() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var html = get(server.port(), "/predator-prey-grid.html").body();
            var toggle = BOX_TOGGLE.matcher(html);
            assertTrue(toggle.find(), "an input with id toggle-boxes");
            assertTrue(toggle.group().contains("type=\"checkbox\""), toggle.group());
            assertTrue(Pattern.compile("\\schecked\\b").matcher(toggle.group()).find(), "on by default: " + toggle.group());
            assertTrue(toggle.group().contains("autocomplete=\"off\""), "a browser does not restore its state: " + toggle.group());
            assertEquals(1, BOX_TOGGLE.matcher(html).results().count(), "one toggle");
            var label = html.substring(html.lastIndexOf("<label", toggle.start()), html.indexOf("</label>", toggle.end()));
            assertTrue(label.contains("Show boxes"), label);

            var script = get(server.port(), "/predator-prey-grid.js").body();
            assertTrue(label.contains("the world's cube"), label);
            assertTrue(script.contains("showToggle: document.getElementById('toggle-boxes'),"), "and hands it on");
            var controls = get(server.port(), "/predator-prey-grid-controls.js");
            assertEquals(200, controls.statusCode());
            assertFalse(Pattern.compile("(?m)^\\s*import\\b").matcher(controls.body()).find(), "it imports nothing");
        } finally {
            server.stop();
        }
    }

    /** The keys are named on the page, in the button's tooltip and in the console's help. */
    @Test
    void theServedPageNamesItsKeys() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var html = get(server.port(), "/predator-prey-grid.html").body();
            int panel = html.indexOf("id=\"controls-panel\""), help = html.indexOf("Keys: X boxes, B bubble outlines, S bubble spheres");
            assertTrue(panel > 0 && help > html.indexOf("id=\"btn-stop-record-window\"", panel), "a line under the controls");
            assertTrue(html.contains("<button id=\"btn-toggle-bubbles\" title=\"Bubble outlines. Key: B\">"));
            var script = get(server.port(), "/predator-prey-grid.js").body();
            assertTrue(script.contains("'X\\' toggles the boxes, \\'B\\' the bubble outlines, \\'S\\' the bubble spheres"),
                       "the console's help line");
        } finally {
            server.stop();
        }
    }

    /**
     * TEXT CHECKS on the served files; they do not run the page. The JavaScript tests ({@link PredatorPreyGridPageBoxesTest},
     * {@link PredatorPreyGridPageStatusPollTest}) cover the module's behaviour with fakes, so what they cannot reach is the
     * page script's wiring, and this test matches these lines of {@code predator-prey-grid.js} as text:
     * <ul>
     * <li>the import of {@code createEntityBoxes} and {@code createStatusPoller};
     * <li>the reach checkbox passed as {@code toggle}, and {@code worldSize: () => worldSize};
     * <li>the outline made as {@code new THREE.LineSegments(unitBoxEdges, new THREE.LineBasicMaterial(material))},
     *     {@code scene.add} to show it, and {@code scene.remove} with {@code material.dispose()} to hide it;
     * <li>{@code fetchFn: (url, options) => fetch(url, options)} and the {@code /api/status} url, so the signal the module
     *     passes reaches {@code fetch};
     * <li>the abort controller, {@code setTimeout} and {@code clearTimeout} passed as the poller's collaborators, the 5 s
     *     timeout, and the poll started on {@code setInterval};
     * <li>a frame's boxes queued with it in the entity socket's message handler and drawn from what the motion reads back;
     *     {@code entityMotion.dropAttached()} and {@code entityBoxes.clear()} in its close handler;
     * <li>each species drawn through {@code drawSpecies}, which may rebuild its mesh;
     * <li>the bubble socket only keeping the newest list, which goes with the next frame and is put up from there;
     * <li>the body size read from the address through {@code URLSearchParams}, which throws on no address, and the scale
     *     each frame taken from the size control;
     * <li>the switches of {@code predator-prey-grid-controls.js}: applied to every outline, sphere, label and grid made,
     *     and flipped by their buttons; the keys; Reset Camera; the controls that rest with the boxes off; and each recorder
     *     started and stopped. Where one collaborator is passed to more than one call, the pattern is held to its call;
     * <li>no {@code alert(} call, and an element in the HTML for every id the script asks for;
     * </ul>
     * and, in the HTML, the legend's CSS {@code max-width: 260px}. A mistake in the page script that these patterns do not
     * match, such as a wrong DOM id in {@code render}, still breaks the page without failing a test.
     */
    @Test
    void theServedPageHandsTheTestedModuleItsCollaboratorsAndTheLegendIsNarrow() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var html = get(server.port(), "/predator-prey-grid.html").body();
            var legend = Pattern.compile("(?s)\\.legend\\s*\\{[^}]*\\}").matcher(html);
            assertTrue(legend.find(), "a .legend rule");
            assertTrue(legend.group().contains("max-width: 260px;"), "TEXT CHECK of the CSS, not a rendering: " + legend.group());

            int counts = html.indexOf("id=\"stat-predators\""), rows = html.indexOf("id=\"predation-rows\"");
            assertTrue(counts > 0 && rows > counts && rows < html.indexOf("id=\"stat-shortfall\""),
                       "TEXT CHECK: born, caught and starved come right after the two counts");

            // With the module that makes the meshes, which the page of the camera shares
            var page = get(server.port(), "/predator-prey-grid.js").body() + get(server.port(), "/predator-prey-grid-species.js").body();
            var wiring = new String[] {
                "import { boxesById, createEntityBoxes, createStatusPoller, statusPanels } from './predator-prey-grid-boxes.js';",
                "const { beside, below } = statusPanels(rows);",
                "showRows(document.getElementById('predation-rows'), beside);",
                "showRows(document.getElementById('status-rows'), below);",
                "import { createEntityMotion } from './predator-prey-grid-motion.js';",
                "entityMotion.frame(entities, performance.now(), tick, { boxes: boxesById(leafBoxes), bubbles: newestBubbles });",
                "newestBubbles = data.bubbles;",
                "const bubbles = outlinesDue(carried, newestBubbles, silent);",
                "showBubbles(bubbles);",
                "import { createCapture, createKeyHandler, createLayerSwitch, createRecordingPanel, disableWithoutBoxes, resetView }",
                "from './predator-prey-grid-controls.js';",
                "resetView(camera, controls, RESET_VIEW, worldSize);",
                "boundarySwitch.apply(boundary);",
                "sphereSwitch.apply(sphere);",
                "sphereSwitch.apply(label);",
                "gridSwitch.apply(gridHelper);",
                "gridSwitch.apply(worldLine);",
                "gridSwitch.flip();",
                "const scale = entityScale * bodySizeControl.size();",
                "recording.starting('window');",
                "updateEntities(data.entities, data.tick, data.entityBoxes);",
                "drawSpecies(species, entityMotion, now, scale, buildMesh, view);",
                "entityBoxes.draw(carried.from?.boxes ?? null, carried.to?.boxes ?? null, carried.a);",
                "entityBoxes.cover(species.mesh.instanceMatrix.array, entityMotion.alive(species.type));",
                "readBodySize(new URLSearchParams(window.location.search).get('bodySize'), storedBodySize);",
                "const carried = entityMotion.attached();",
                "const silent = entityMotion.silent(now);",
                "import { BODIES, createBody, createSwimPatch } from './predator-prey-grid-bodies.js';",
                "import { createSpeciesMeshes } from './predator-prey-grid-species.js';",
                "const { species: entitySpecies, grow: buildMesh } = createSpeciesMeshes(scene);",
                "patchSwim(shader, {",
                "drawEntities(currentTime);",
                "toggle: document.getElementById('toggle-reach'),",
                "worldSize: () => worldSize,",
                "createLines: (material) => new THREE.LineSegments(unitBoxEdges, new THREE.LineBasicMaterial(material)),",
                "show: (lines) => scene.add(lines),",
                "scene.remove(lines);",
                "lines.material.dispose();",
                "fetchFn: (url, options) => fetch(url, options),",
                "url: `${window.location.protocol}//${window.location.host}/api/status`,",
                "createAbortController: () => new AbortController(),",
                "setTimer: (callback, ms) => setTimeout(callback, ms),",
                "clearTimer: (timer) => clearTimeout(timer),",
                "timeoutMs: STATUS_FETCH_TIMEOUT_MS",
                "const STATUS_FETCH_TIMEOUT_MS = 5000;",
                "setInterval(statusPoller.poll, STATUS_POLL_MS);"
            };
            for (var line : wiring) {
                assertTrue(page.contains(line), "TEXT CHECK: the page script has the line " + line);
            }
            // cover() stretches what draw() has just placed: before it, the next draw would put the outlines back.
            assertTrue(page.indexOf("entityBoxes.draw(carried.from") < page.indexOf("entityBoxes.cover(species"),
                       "TEXT CHECK: the boxes are drawn before they are stretched");
            assertTrue(Pattern.compile("(?s)hide: \\(lines\\) => \\{\\s*scene\\.remove\\(lines\\);\\s*lines\\.material\\.dispose\\(\\);").matcher(page).find(),
                       "TEXT CHECK: hiding an outline removes it from the scene and disposes its material");
            assertTrue(Pattern.compile("(?s)entityWs\\.onclose = \\(\\) => \\{[^}]*entityMotion\\.dropAttached\\(\\);[^}]*entityBoxes\\.clear\\(\\);").matcher(page).find(),
                       "TEXT CHECK: the entity socket's close forgets the queued boxes and clears the drawn ones");
            // Each held to its own call: [^}]* and [^;]* stop it from being satisfied by the next one.
            var showBoxes = "showToggle: document\\.getElementById\\('toggle-boxes'\\),";
            for (var call : new String[] {
                "const boundarySwitch = createLayerSwitch\\(\\{[^}]*" + showBoxes + "[^}]*objects: \\(\\) => bubbleBoundaries",
                "const gridSwitch = createLayerSwitch\\(\\{[^}]*" + showBoxes + "[^}]*isBox: \\(object\\) => object === worldLine,",
                "createEntityBoxes\\(\\{[^}]*" + showBoxes,
                "createKeyHandler\\(\\{\\s*spheres: sphereSwitch,\\s*boundaries: boundarySwitch,\\s*" + showBoxes,
                "disableWithoutBoxes\\(document\\.getElementById\\('toggle-boxes'\\),\\s*\\[document\\.getElementById\\('toggle-reach'\\), "
                + "document\\.getElementById\\('btn-toggle-bubbles'\\)\\]\\);",
                "const canvasCapture = createCapture\\(\\{\\s*panel: recording,\\s*name: 'canvas',",
                "const windowCapture = createCapture\\(\\{\\s*panel: recording,\\s*name: 'window',",
                "getElementById\\('btn-reset-camera'\\)[^}]*resetCamera\\(\\);",
                "getElementById\\('btn-toggle-bubbles'\\)\\.addEventListener[^}]*boundarySwitch\\.flip\\(\\);",
                "getElementById\\('btn-toggle-grid'\\)[^}]*gridSwitch\\.flip\\(\\);",
                "getElementById\\('btn-record'\\)[^;]*?canvasCapture\\.start\\(renderer\\.domElement\\.captureStream\\(60\\)\\);"
                + "[^}]*\\} catch \\(err\\) \\{[^}]*recording\\.failed\\('canvas'\\);",
                "windowCapture\\.start\\(displayStream\\);[^}]*'ended', \\(\\) => windowCapture\\.stop\\(\\)\\);"
                + "[^}]*\\} catch \\(err\\) \\{[^}]*recording\\.failed\\('window'\\);",
                "getElementById\\('btn-stop-record'\\)[^}]*canvasCapture\\.stop\\(\\);",
                "getElementById\\('btn-stop-record-window'\\)[^}]*windowCapture\\.stop\\(\\);" }) {
                assertTrue(Pattern.compile(call).matcher(page).find(), "TEXT CHECK: " + call);
            }
            assertFalse(page.contains("entityBoxes.update("), "TEXT CHECK: no frame's boxes are drawn on arrival");
            var bubbleHandler = Pattern.compile("(?s)bubbleWs\\.onmessage = \\(event\\) => \\{.*?\n    \\};").matcher(page);
            assertTrue(bubbleHandler.find(), "the bubble socket's handler");
            assertFalse(bubbleHandler.group().contains("applyBubbleUpdate") || bubbleHandler.group().contains("showBubbles"),
                        "TEXT CHECK: no leaf outline is put up on arrival: " + bubbleHandler.group());
            assertFalse(Pattern.compile("\\balert\\(\\s*['\"`]").matcher(page).find(),
                        "TEXT CHECK: alert() blocks the page while the stream's frames queue up");
            var ids = Pattern.compile("getElementById\\('([^']+)'\\)").matcher(page);
            int asked = 0;
            while (ids.find()) {
                assertTrue(html.contains("id=\"" + ids.group(1) + "\""), "TEXT CHECK: the HTML has id " + ids.group(1));
                asked++;
            }
            assertTrue(asked > 20, "ids checked: " + asked);
        } finally {
            server.stop();
        }
    }
}
