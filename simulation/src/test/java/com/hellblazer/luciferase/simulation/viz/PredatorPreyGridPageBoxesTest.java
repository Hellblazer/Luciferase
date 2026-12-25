/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The entity-box code of the demo page (Luciferase-tdfpz): the pure functions of {@code predator-prey-grid-boxes.js}
 * and {@code createEntityBoxes}, which the page runs with Three.js and the scene passed in. The module runs under
 * GraalJS ({@link PageScript}); the fakes below stand for the scene, the checkbox and the world size.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageBoxesTest {

    /**
     * The collaborators of createEntityBoxes: a checkbox (with {@code set(v)} to change it as a click does), a world size,
     * and a scene that logs what is created, shown and hidden. An outline is {material, visible, position, scale}; its
     * position and scale record what {@code set(x, y, z)} was called with, as Three.js's vectors would take it.
     */
    private static final String FAKES = """
        (() => {
            let size = 100;
            const log = { created: [], shown: [], hidden: [] };
            const vector = () => ({ x: null, y: null, z: null, set(x, y, z) { this.x = x; this.y = y; this.z = z; } });
            const checkbox = (checked) => ({
                checked,
                listeners: [],
                addEventListener(type, listener) { this.listeners.push([type, listener]); },
                set(value) {
                    this.checked = value;
                    for (const [type, listener] of this.listeners) { if (type === 'change') { listener({ target: this }); } }
                }
            });
            const toggle = checkbox(false);
            const showToggle = checkbox(true);   // "Show boxes", given to createEntityBoxes by the tests of it
            return {
                log, toggle, showToggle,
                setWorldSize(value) { size = value; },
                deps: {
                    toggle,
                    worldSize: () => size,
                    createLines: (material) => {
                        const o = { material, visible: true, position: vector(), scale: vector() };
                        log.created.push(o);
                        return o;
                    },
                    show: (o) => { log.shown.push(o); },
                    hide: (o) => { log.hidden.push(o); }
                }
            };
        })()
        """;

    private PageScript page;
    private Value boxes;

    @BeforeEach
    void open() {
        page = new PageScript();
        boxes = page.module("predator-prey-grid-boxes.js");
    }

    @AfterEach
    void close() {
        if (page != null) {   // the constructor may have failed, and that failure is the one to see
            page.close();
        }
    }

    private Value json(String text) {
        return page.eval("(" + text + ")");
    }

    private Value call(String function, Object... args) {
        return boxes.getMember(function).execute(args);
    }

    private static Value member(Value object, String name) {
        return object.getMember(name);
    }

    // ---- readEntityBoxes -------------------------------------------------------------------------------------------------

    private static final String MIN = "\"min\":{\"x\":1,\"y\":2,\"z\":3}";
    private static final String MAX = "\"max\":{\"x\":4,\"y\":6,\"z\":8}";

    @Test
    void aBoxWithAFiniteReachIsReadWithItsNumber() {
        var entries = call("readEntityBoxes", json("[{\"id\":\"a\",\"empty\":false," + MIN + "," + MAX + ",\"r\":2.5}]"));
        assertEquals(1, entries.getArraySize());
        var entry = entries.getArrayElement(0);
        assertEquals("a", member(entry, "id").asString());
        assertFalse(member(entry, "empty").asBoolean());
        assertEquals(2.5, member(entry, "r").asDouble());
        assertFalse(member(entry, "unbounded").asBoolean());
        assertEquals(4.0, member(member(entry, "max"), "x").asDouble());
    }

    @Test
    void aBoxWithAnUnboundedReachIsReadAsUnboundedWithNoNumber() {
        var entries = call("readEntityBoxes", json("[{\"id\":\"a\",\"empty\":false," + MIN + "," + MAX + ",\"rUnbounded\":true}]"));
        assertEquals(1, entries.getArraySize());
        var entry = entries.getArrayElement(0);
        assertTrue(member(entry, "unbounded").asBoolean());
        assertTrue(member(entry, "r").isNull(), "an unbounded reach has no number");
    }

    @Test
    void anUnboundedMarkerWinsOverANumber() {
        var entries = call("readEntityBoxes", json("[{\"id\":\"a\",\"empty\":false," + MIN + "," + MAX + ",\"r\":3,\"rUnbounded\":true}]"));
        assertTrue(member(entries.getArrayElement(0), "unbounded").asBoolean());
    }

    @Test
    void aBoxWithNeitherARNorTheMarkerIsLeftOut() {
        var entries = call("readEntityBoxes", json("[{\"id\":\"a\",\"empty\":false," + MIN + "," + MAX + "}]"));
        assertEquals(0, entries.getArraySize());
    }

    @Test
    void anEmptyLeafIsReadWithNoCorners() {
        var entries = call("readEntityBoxes", json("[{\"id\":\"e\",\"empty\":true}]"));
        assertEquals(1, entries.getArraySize());
        var entry = entries.getArrayElement(0);
        assertTrue(member(entry, "empty").asBoolean());
        assertFalse(entry.hasMember("min"));
    }

    @Test
    void malformedEntriesAreLeftOutAndTheGoodOnesStay() {
        var entries = call("readEntityBoxes", json("""
            [null, 7, "x", {},
             {"id":5,"empty":true},
             {"id":"no-empty-flag","min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":1},
             {"id":"string-r","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":"1"},
             {"id":"null-r","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":null},
             {"id":"string-marker","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"rUnbounded":"true"},
             {"id":"no-min","empty":false,"max":{"x":4,"y":6,"z":8},"r":1},
             {"id":"short-max","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6},"r":1},
             {"id":"string-corner","empty":false,"min":{"x":"1","y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":1},
             {"id":"nan-r","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":NaN},
             {"id":"infinite-r","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":Infinity},
             {"id":"infinite-corner","empty":false,"min":{"x":-Infinity,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":1},
             {"id":"good","empty":false,"min":{"x":1,"y":2,"z":3},"max":{"x":4,"y":6,"z":8},"r":1}]
            """));
        assertEquals(1, entries.getArraySize(), "only the good entry is read");
        assertEquals("good", member(entries.getArrayElement(0), "id").asString());
    }

    @Test
    void anythingButAnArrayGivesNoEntries() {
        for (var notAnArray : new String[] { "undefined", "null", "{}", "\"boxes\"", "5" }) {
            assertEquals(0, call("readEntityBoxes", json(notAnArray)).getArraySize(), notAnArray);
        }
        assertEquals(0, call("readEntityBoxes").getArraySize(), "no argument");
    }

    // ---- reachGrowth and boxPlacement ------------------------------------------------------------------------------------

    @Test
    void aBoundedReachGrowsTheBoxByR() {
        assertEquals(2.5, call("reachGrowth", json("{\"r\":2.5,\"unbounded\":false}"), 100).asDouble());
    }

    @Test
    void anUnboundedReachGrowsTheBoxByTheWorldAndAtLeastOne() {
        var unbounded = json("{\"r\":null,\"unbounded\":true}");
        assertEquals(256.0, call("reachGrowth", unbounded, 256).asDouble());
        assertEquals(1.0, call("reachGrowth", unbounded, 0).asDouble(), "the world is not known yet");
        assertEquals(1.0, call("reachGrowth", unbounded, 0.25).asDouble());
    }

    @Test
    void aBoxIsPlacedAtItsCentreGrownOnEverySide() {
        var placement = call("boxPlacement", json("{\"x\":1,\"y\":2,\"z\":3}"), json("{\"x\":4,\"y\":6,\"z\":8}"), 0.5, 0.1);
        assertEquals(2.5, member(placement, "cx").asDouble());
        assertEquals(4.0, member(placement, "cy").asDouble());
        assertEquals(5.5, member(placement, "cz").asDouble());
        assertEquals(4.0, member(placement, "sx").asDouble());   // 3 + 2 * 0.5
        assertEquals(5.0, member(placement, "sy").asDouble());   // 4 + 1
        assertEquals(6.0, member(placement, "sz").asDouble());   // 5 + 1
    }

    @Test
    void aBoxShorterThanTheMinimumEdgeIsDrawnAtTheMinimumCentredOnTheBox() {
        var placement = call("boxPlacement", json("{\"x\":10,\"y\":10,\"z\":10}"), json("{\"x\":10,\"y\":12,\"z\":10}"), 0, 0.4);
        assertEquals(10.0, member(placement, "cx").asDouble());
        assertEquals(11.0, member(placement, "cy").asDouble());
        assertEquals(0.4, member(placement, "sx").asDouble(), "a point is drawn at the minimum edge");
        assertEquals(2.0, member(placement, "sy").asDouble(), "a long edge is not changed");
        assertEquals(0.4, member(placement, "sz").asDouble());
    }

    // ---- statusRows ------------------------------------------------------------------------------------------------------

    private String rows(Value rows) {
        var text = new StringBuilder();
        for (long i = 0; i < rows.getArraySize(); i++) {
            var row = rows.getArrayElement(i);
            text.append(row.getArrayElement(0).asString()).append('=').append(row.getArrayElement(1).asString()).append(';');
        }
        return text.toString();
    }

    @Test
    void statusRowsSumTheLeavesAndShowTheRunsCounters() {
        var status = json("""
            {"tick":30,"bubbles":[{"ghostsHeld":3,"ghostsSent":4,"entityBoxEmpty":false},
                                  {"ghostsHeld":5,"entityBoxEmpty":true},
                                  {"ghostsSent":1,"entityBoxEmpty":true}],
             "splitsRefusedByClearance":{"total":7,"thisTick":2},
             "movesRefusedNonFinite":6,"slackBeyondClearance":1,"advertsFromNonCandidates":0}
            """);
        assertEquals("Tick=30;Ghosts held=8;Ghosts sent=5;Empty boxes=2;Splits refused (clearance)=7 (+2);"
                     + "Moves refused (non-finite)=6;Slack beyond clearance=1;Adverts, non-candidate=0;",
                     rows(call("statusRows", status)));
    }

    /** Born, caught and starved go beside the two counts, and are not shown a second time among the other rows. */
    @Test
    void thePredationRowsStandBesideTheCounts() {
        var panels = call("statusPanels", call("statusRows", json("{\"tick\":4,\"bubbles\":[],\"catches\":7,\"births\":2,"
                                                                 + "\"starved\":1}")));
        assertEquals("Born=2;Caught=7;Starved=1;", rows(panels.getMember("beside")));
        var below = rows(panels.getMember("below"));
        assertTrue(below.startsWith("Tick=4;") && !below.contains("Born") && !below.contains("Caught")
                   && !below.contains("Starved"), below);
        assertEquals("", rows(call("statusPanels", call("statusRows", json("{\"bubbles\":[]}"))).getMember("beside")),
                     "a status without the counters");
    }

    @Test
    void theSpeedRowShowsTheSpeedAskedForAndWhatWasReachedWhenBehind() {
        assertEquals("Speed=3x", rows(call("statusRows", json("{\"bubbles\":[],\"playback\":{\"speed\":3,\"behind\":false}}")))
                                 .split(";")[1], "second, after the tick");
        assertEquals("3x", call("playbackText", json("{\"speed\":3,\"reachedSpeed\":2.99,\"behind\":false}")).asString());
        assertEquals("2.1x of 3x", call("playbackText", json("{\"speed\":3,\"reachedSpeed\":2.08,\"behind\":true}")).asString());
        assertEquals("0.5x", call("playbackText", json("{\"speed\":0.5,\"behind\":false}")).asString());
        assertEquals("3x", call("playbackText", json("{\"speed\":3,\"behind\":true}")).asString(), "behind with no reached speed yet");
        for (var none : new String[] { "null", "undefined", "{}", "{\"speed\":\"3\"}" }) {
            assertTrue(call("playbackText", json(none)).isNull(), none);
        }
    }

    @Test
    void aFieldTheStatusLacksShowsAsADash() {
        assertEquals("Tick=\u2013;Ghosts held=0;Ghosts sent=0;Empty boxes=0;Splits refused (clearance)=\u2013;"
                     + "Moves refused (non-finite)=\u2013;Slack beyond clearance=\u2013;Adverts, non-candidate=\u2013;",
                     rows(call("statusRows", json("{\"bubbles\":[]}"))));
        assertEquals("7 (\u2013)", call("statusRows", json("{\"bubbles\":[],\"splitsRefusedByClearance\":{\"total\":7}}"))
                                       .getArrayElement(4).getArrayElement(1).asString(), "a total with no count for this tick");
        assertEquals("\u2013", call("statusRows", json("{\"bubbles\":[],\"tick\":\"x\"}")).getArrayElement(0).getArrayElement(1).asString(),
                     "a value that is not a number");
    }

    @Test
    void statusRowsAreEmptyForAnythingButAStatusWithBubbles() {
        for (var notAStatus : new String[] { "undefined", "null", "{}", "{\"bubbles\":5}", "\"x\"" }) {
            assertEquals(0, call("statusRows", json(notAStatus)).getArraySize(), notAStatus);
        }
    }

    // ---- the colours -----------------------------------------------------------------------------------------------------

    @Test
    void theColoursAndOpacitiesAreTheDocumentedOnes() {
        assertEquals(0xff7a00, boxes.getMember("REACH_COLOR").asInt());
        assertEquals(0xffffff, boxes.getMember("ENTITY_BOX_COLOR").asInt());
        assertEquals(0.95, boxes.getMember("ENTITY_BOX_OPACITY").asDouble());
        assertEquals(0.9, boxes.getMember("REACH_OPACITY").asDouble());
    }

    @Test
    void placeBoxSetsThePositionToTheCentreAndTheScaleToTheEdgesAxisByAxis() {
        var outline = page.eval("""
            (() => {
                const vector = () => ({ calls: 0, set(x, y, z) { this.calls++; this.x = x; this.y = y; this.z = z; } });
                return { position: vector(), scale: vector() };
            })()
            """);
        call("placeBox", outline, json("{\"cx\":1,\"cy\":2,\"cz\":3,\"sx\":4,\"sy\":5,\"sz\":6}"));
        var position = outline.getMember("position");
        var scale = outline.getMember("scale");
        assertEquals(1, position.getMember("calls").asInt());
        assertEquals(1, scale.getMember("calls").asInt());
        assertEquals(1.0, position.getMember("x").asDouble());
        assertEquals(2.0, position.getMember("y").asDouble());
        assertEquals(3.0, position.getMember("z").asDouble());
        assertEquals(4.0, scale.getMember("x").asDouble());
        assertEquals(5.0, scale.getMember("y").asDouble());
        assertEquals(6.0, scale.getMember("z").asDouble());
    }

    @Test
    void thePageTestsRunOnTheInterpreterRuntime() {
        assertEquals(PageScript.INTERPRETER_RUNTIME, page.runtime());
    }

    // ---- createEntityBoxes: what is drawn, the reach toggle, what is cleared -----------------------------------------------

    private static final String ONE_BOX =
        "{\"entityBoxes\":[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":10,\"y\":10,\"z\":10},\"max\":{\"x\":20,\"y\":30,\"z\":40},\"r\":5}]}";

    private Value entityBoxes(Value host) {
        return call("createEntityBoxes", host.getMember("deps"));
    }

    /** The x, y or z a fake outline's position or scale was last set to. */
    private static double at(Value outline, String vector, String axis) {
        return outline.getMember(vector).getMember(axis).asDouble();
    }

    private static int size(Value host, String list) {
        return (int) host.getMember("log").getMember(list).getArraySize();
    }

    @Test
    void aBoxAndItsReachAreDrawnWhiteAndOrangeAndPlacedGrownByR() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        var log = host.getMember("log");
        assertEquals(2, size(host, "created"));
        assertEquals(2, size(host, "shown"));
        var box = log.getMember("created").getArrayElement(0);
        var reach = log.getMember("created").getArrayElement(1);
        assertEquals(10.0, at(box, "scale", "x"));
        assertEquals(20.0, at(box, "scale", "y"));
        assertEquals(30.0, at(box, "scale", "z"));
        assertEquals(15.0, at(box, "position", "x"));
        assertEquals(20.0, at(box, "position", "y"));
        assertEquals(25.0, at(box, "position", "z"));
        assertEquals(20.0, at(reach, "scale", "x"), "10 grown by 5 on each side");
        assertEquals(30.0, at(reach, "scale", "y"));
        assertEquals(40.0, at(reach, "scale", "z"));
        assertEquals(15.0, at(reach, "position", "x"), "the same centre");
        assertEquals(20.0, at(reach, "position", "y"));
        assertEquals(25.0, at(reach, "position", "z"));
    }

    /** The module, not the page, says how each kind of outline looks: the page only builds the Three.js object from it. */
    @Test
    void theBoxIsCreatedWhiteAndTheReachOrangeWithTheirOpacities() {
        var host = page.eval(FAKES);
        entityBoxes(host).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        var created = host.getMember("log").getMember("created");
        var box = created.getArrayElement(0).getMember("material");
        var reach = created.getArrayElement(1).getMember("material");
        assertEquals(0xffffff, box.getMember("color").asInt(), "the box is white");
        assertEquals(0.95, box.getMember("opacity").asDouble());
        assertEquals(0xff7a00, reach.getMember("color").asInt(), "the reach is orange");
        assertEquals(0.9, reach.getMember("opacity").asDouble());
        assertNotEquals(box.getMember("color").asInt(), reach.getMember("color").asInt(), "the two kinds differ on screen");
        for (var material : new Value[] { box, reach }) {
            assertTrue(material.getMember("transparent").asBoolean());
            assertFalse(material.getMember("depthWrite").asBoolean(), "an outline does not write depth");
        }
        assertEquals(boxes.getMember("ENTITY_BOX_COLOR").asInt(), box.getMember("color").asInt());
        assertEquals(boxes.getMember("REACH_COLOR").asInt(), reach.getMember("color").asInt());
    }

    /** What the page puts in the scene is what the module created: the box and then its reach, the same objects it places. */
    @Test
    void whatIsShownIsWhatWasCreated() {
        var host = page.eval(FAKES);
        entityBoxes(host).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        var log = host.getMember("log");
        var same = page.eval("(a, b) => a === b");
        for (int i = 0; i < 2; i++) {
            assertTrue(same.execute(log.getMember("shown").getArrayElement(i), log.getMember("created").getArrayElement(i)).asBoolean(),
                       "outline " + i);
        }
    }

    @Test
    void anUnboundedReachIsDrawnGrownByTheWorldSize() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        host.getMember("setWorldSize").execute(256);
        drawing.getMember("update").execute(json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":10,\"y\":10,\"z\":10},"
                                                 + "\"max\":{\"x\":20,\"y\":30,\"z\":40},\"rUnbounded\":true}]"));
        var reach = host.getMember("log").getMember("created").getArrayElement(1);
        assertEquals(10.0 + 2 * 256, at(reach, "scale", "x"));
    }

    @Test
    void aBoxAroundOnePointIsDrawnAtAFractionOfTheWorldAndAtOneWhileTheWorldIsUnknown() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        var point = json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":5,\"y\":5,\"z\":5},\"max\":{\"x\":5,\"y\":5,\"z\":5},\"r\":0}]");
        drawing.getMember("update").execute(point);
        var box = host.getMember("log").getMember("created").getArrayElement(0);
        assertEquals(0.4, at(box, "scale", "x"), 1e-9,
                     "MIN_BOX_EDGE_FRACTION (0.004) of a world of 100");
        host.getMember("setWorldSize").execute(0);
        drawing.getMember("update").execute(point);
        assertEquals(1.0, at(box, "scale", "x"), "world not known: one");
    }

    @Test
    void theReachIsOffByDefaultBecauseTheCheckboxIsUnchecked() {
        var host = page.eval(FAKES);
        assertFalse(host.getMember("toggle").getMember("checked").asBoolean(), "the fake stands for the HTML's unchecked box");
        entityBoxes(host).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        var created = host.getMember("log").getMember("created");
        assertTrue(created.getArrayElement(0).getMember("visible").asBoolean(), "the box is visible");
        assertFalse(created.getArrayElement(1).getMember("visible").asBoolean(), "the reach is not");
    }

    @Test
    void theInitialReachStateIsTheCheckboxsOwn() {
        var host = page.eval(FAKES);
        host.getMember("toggle").putMember("checked", true);
        entityBoxes(host).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        assertTrue(host.getMember("log").getMember("created").getArrayElement(1).getMember("visible").asBoolean(),
                   "a box checked when the page loads shows the reach from the first frame");
    }

    @Test
    void theToggleChangesTheReachOfTheBoxesDrawnAndOfTheOnesDrawnLater() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        var toggle = host.getMember("toggle");
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        var created = host.getMember("log").getMember("created");
        var reachA = created.getArrayElement(1);
        assertFalse(reachA.getMember("visible").asBoolean());

        toggle.getMember("set").execute(true);
        assertTrue(reachA.getMember("visible").asBoolean(), "a box drawn before the click shows its reach");
        assertTrue(created.getArrayElement(0).getMember("visible").asBoolean(), "the box stays visible");

        drawing.getMember("update").execute(json("[{\"id\":\"b\",\"empty\":false,\"min\":{\"x\":1,\"y\":1,\"z\":1},"
                                                 + "\"max\":{\"x\":2,\"y\":2,\"z\":2},\"r\":1}]"));
        var reachB = created.getArrayElement(3);
        assertTrue(reachB.getMember("visible").asBoolean(), "a box created after the click starts with the reach on");

        toggle.getMember("set").execute(false);
        assertFalse(reachB.getMember("visible").asBoolean());
        drawing.getMember("update").execute(json("[{\"id\":\"c\",\"empty\":false,\"min\":{\"x\":1,\"y\":1,\"z\":1},"
                                                 + "\"max\":{\"x\":2,\"y\":2,\"z\":2},\"r\":1}]"));
        assertFalse(created.getArrayElement(5).getMember("visible").asBoolean(), "and off again for a later one");
    }

    /** The boxes with the "Show boxes" checkbox too, after {@code checked} has been set on it. */
    private Value entityBoxesWithShow(Value host, boolean checked) {
        host.getMember("showToggle").putMember("checked", checked);
        host.getMember("deps").putMember("showToggle", host.getMember("showToggle"));
        return entityBoxes(host);
    }

    private static boolean visible(Value host, int outline) {
        return host.getMember("log").getMember("created").getArrayElement(outline).getMember("visible").asBoolean();
    }

    private static final String LEAF_B = "[{\"id\":\"b\",\"empty\":false,\"min\":{\"x\":1,\"y\":1,\"z\":1},"
                                         + "\"max\":{\"x\":2,\"y\":2,\"z\":2},\"r\":1}]";

    @Test
    void theBoxesShowByDefaultAndAnUncheckedShowBoxesHidesThemFromTheFirstFrame() {
        var host = page.eval(FAKES);
        assertTrue(host.getMember("showToggle").getMember("checked").asBoolean(), "the fake stands for the checked box");
        entityBoxesWithShow(host, true).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        assertTrue(visible(host, 0), "the box shows");
        assertFalse(visible(host, 1), "the reach as its own checkbox says");

        var unchecked = page.eval(FAKES);
        unchecked.getMember("toggle").putMember("checked", true);
        entityBoxesWithShow(unchecked, false).getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        assertFalse(visible(unchecked, 0));
        assertFalse(visible(unchecked, 1));
    }

    @Test
    void hidingTheBoxesHidesBoxAndReachAndShowingThemRestoresTheReachOnlyWhenItsToggleIsOn() {
        var host = page.eval(FAKES);
        var drawing = entityBoxesWithShow(host, true);
        var show = host.getMember("showToggle");
        var reach = host.getMember("toggle");
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));

        show.getMember("set").execute(false);
        assertFalse(visible(host, 0), "the box");
        assertFalse(visible(host, 1), "the reach");
        show.getMember("set").execute(true);
        assertTrue(visible(host, 0));
        assertFalse(visible(host, 1), "the reach checkbox is off");

        reach.getMember("set").execute(true);
        show.getMember("set").execute(false);
        assertFalse(visible(host, 1), "hidden whatever the reach checkbox says");
        show.getMember("set").execute(true);
        assertTrue(visible(host, 0));
        assertTrue(visible(host, 1), "the reach checkbox is on");
    }

    @Test
    void aBoxDrawnWhileTheBoxesAreHiddenStaysHidden() {
        var host = page.eval(FAKES);
        var drawing = entityBoxesWithShow(host, true);
        var show = host.getMember("showToggle");
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        show.getMember("set").execute(false);

        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));   // the same leaf, moved again
        assertFalse(visible(host, 0), "placing a box does not turn it on");
        host.getMember("toggle").getMember("set").execute(true);                       // Show reach, meanwhile
        assertFalse(visible(host, 1), "the reach waits for the boxes");
        drawing.getMember("update").execute(json(LEAF_B));                             // a leaf made by a split
        assertFalse(visible(host, 2));
        assertFalse(visible(host, 3));

        show.getMember("set").execute(true);
        assertTrue(visible(host, 2));
        assertTrue(visible(host, 3));
    }

    @Test
    void aFrameKeepsTheObjectsOfALeafItStillHoldsAndMovesThem() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        drawing.getMember("update").execute(json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":0,\"y\":0,\"z\":0},"
                                                 + "\"max\":{\"x\":50,\"y\":50,\"z\":50},\"r\":5}]"));
        assertEquals(2, size(host, "created"), "no new objects for the same leaf");
        assertEquals(0, size(host, "hidden"));
        var box = host.getMember("log").getMember("created").getArrayElement(0);
        assertEquals(50.0, at(box, "scale", "x"));
        assertEquals(1, drawing.getMember("count").execute().asInt());
    }

    @Test
    void aLeafThatIsNotInTheFrameLosesItsBoxAndItsReach() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        drawing.getMember("update").execute(json("[]"));
        assertEquals(2, size(host, "hidden"), "both outlines are taken out");
        assertEquals(0, drawing.getMember("count").execute().asInt());
    }

    @Test
    void aLeafWhoseBoxIsEmptyHasNoneDrawnAndLosesTheOneItHad() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json("[{\"id\":\"e\",\"empty\":true}]"));
        assertEquals(0, size(host, "created"), "an empty box has no corners and is not drawn");
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        drawing.getMember("update").execute(json("[{\"id\":\"a\",\"empty\":true}]"));
        assertEquals(2, size(host, "hidden"));
    }

    @Test
    void aFrameWithNoEntityBoxesClearsThemAll() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":1,\"y\":1,\"z\":1},"
                                                 + "\"max\":{\"x\":2,\"y\":2,\"z\":2},\"r\":1},"
                                                 + "{\"id\":\"b\",\"empty\":false,\"min\":{\"x\":3,\"y\":3,\"z\":3},"
                                                 + "\"max\":{\"x\":4,\"y\":4,\"z\":4},\"r\":1}]"));
        assertEquals(2, drawing.getMember("count").execute().asInt());
        drawing.getMember("update").execute(page.eval("undefined"));
        assertEquals(0, drawing.getMember("count").execute().asInt());
        assertEquals(4, size(host, "hidden"), "both outlines of both leaves");
    }

    /** What the page does when the entity socket closes: clear(), so the boxes do not stay on screen frozen. */
    @Test
    void clearRemovesEveryBoxAndTheNextFrameDrawsThemAgain() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        drawing.getMember("clear").execute();
        assertEquals(0, drawing.getMember("count").execute().asInt());
        assertEquals(2, size(host, "hidden"));
        drawing.getMember("update").execute(json(ONE_BOX).getMember("entityBoxes"));
        assertEquals(4, size(host, "created"), "after a reconnect the leaf is drawn with new outlines");
        assertEquals(1, drawing.getMember("count").execute().asInt());
    }

    @Test
    void clearingBeforeAnyFrameDoesNothing() {
        var host = page.eval(FAKES);
        entityBoxes(host).getMember("clear").execute();
        assertEquals(0, size(host, "hidden"));
    }

    // ---- draw: between one frame's boxes and the next's ------------------------------------------------------------------

    private static String box(String id, double minX, double maxX, double r) {
        return "{\"id\":\"" + id + "\",\"empty\":false,\"min\":{\"x\":" + minX + ",\"y\":0,\"z\":0},"
               + "\"max\":{\"x\":" + maxX + ",\"y\":10,\"z\":10},\"r\":" + r + "}";
    }

    private Value byId(String... entries) {
        return call("boxesById", json("[" + String.join(",", entries) + "]"));
    }

    /** {low x, high x} of an outline, from its centre and its scale. */
    private static double[] extentX(Value outline) {
        double centre = member(member(outline, "position"), "x").asDouble();
        double edge = member(member(outline, "scale"), "x").asDouble();
        return new double[] { centre - edge / 2, centre + edge / 2 };
    }

    @Test
    void aSideThatMovesOutIsInterpolatedAndOneThatMovesInIsHeldUntilTheNextFrame() {
        var fakes = page.eval(FAKES);
        var drawn = boxes.getMember("createEntityBoxes").execute(member(fakes, "deps"));
        // The low side moves in (10 to 30), the high side out (50 to 90).
        var from = byId(box("a", 10, 50, 2));
        var to = byId(box("a", 30, 90, 6));
        drawn.getMember("draw").execute(from, to, 0.5);
        var white = member(member(fakes, "log"), "created").getArrayElement(0);
        var reach = member(member(fakes, "log"), "created").getArrayElement(1);
        assertArrayEquals(new double[] { 10, 70 }, extentX(white), 1e-9, "held low side, interpolated high side");
        assertArrayEquals(new double[] { 10 - 4, 70 + 4 }, extentX(reach), 1e-9, "R interpolated");
        drawn.getMember("draw").execute(from, to, 1.0);
        assertArrayEquals(new double[] { 30, 90 }, extentX(white), 1e-9, "the second frame's box, once it is reached");
        // And the other way round: the high side moves in, the low side out.
        drawn.getMember("draw").execute(to, from, 0.25);
        assertArrayEquals(new double[] { 25, 90 }, extentX(white), 1e-9);
        assertEquals(1, drawn.getMember("count").execute().asInt(), "the same outlines all along");
        assertEquals(2, member(member(fakes, "log"), "created").getArraySize());
    }

    /**
     * Instance matrices as the motion module writes them: column-major 4x4, the third column as long as the size the
     * entity is drawn at, the position in the fourth. {x, size} per entity, all at y and z of 5.
     */
    private Value instances(double[]... entities) {
        var numbers = new StringBuilder();
        for (var e : entities) {
            numbers.append("1,0,0,0, 0,1,0,0, 0,0,").append(e[1]).append(",0, ").append(e[0]).append(",5,5,1,");
        }
        return page.eval("new Float32Array([" + numbers + "])");
    }

    @Test
    void anEntityThatNoOutlineHoldsStretchesTheNearestOneUntilTheNextDraw() {
        var fakes = page.eval(FAKES);
        member(fakes, "deps").putMember("showToggle", member(fakes, "showToggle"));
        var drawn = boxes.getMember("createEntityBoxes").execute(member(fakes, "deps"));
        var frame = byId(box("a", 0, 10, 2), box("b", 30, 40, 2));
        drawn.getMember("draw").execute(frame, frame, 0);
        var created = member(member(fakes, "log"), "created");
        var a = created.getArrayElement(0);
        var reachA = created.getArrayElement(1);
        var b = created.getArrayElement(2);
        // One inside a box, one between them, one not visible yet, one still growing in; then, past the count, one that is
        // shrinking away.
        var matrices = instances(new double[] { 5, 1 }, new double[] { 13, 1 }, new double[] { 100, 0 },
                                 new double[] { 26, 0.5 }, new double[] { 20, 1 });
        drawn.getMember("cover").execute(matrices, 4);
        assertArrayEquals(new double[] { 0, 13 }, extentX(a), 1e-5, "stretched to the one between, not to the shrinking one");
        assertArrayEquals(new double[] { -2, 15 }, extentX(reachA), 1e-5, "the reach goes with its box");
        assertArrayEquals(new double[] { 26, 40 }, extentX(b), 1e-5, "the one growing in is swimming too");
        drawn.getMember("draw").execute(frame, frame, 0);
        assertArrayEquals(new double[] { 0, 10 }, extentX(a), 1e-9, "the next draw starts from the boxes again");
        assertArrayEquals(new double[] { 30, 40 }, extentX(b), 1e-9);
        member(fakes, "showToggle").invokeMember("set", false);
        drawn.getMember("cover").execute(matrices, 4);
        assertArrayEquals(new double[] { 0, 10 }, extentX(a), 1e-9, "with the boxes switched off there is nothing to do");
    }

    @Test
    void whichOutlineStretchesDoesNotDependOnTheOrderOfTheEntities() {
        // 19 is 9 from a; 24 is 6 from b and 14 from a, but only 5 from a once a reaches to 19.
        for (var order : new double[][] { { 19, 24 }, { 24, 19 } }) {
            var fakes = page.eval(FAKES);
            var drawn = boxes.getMember("createEntityBoxes").execute(member(fakes, "deps"));
            var frame = byId(box("a", 0, 10, 2), box("b", 30, 40, 2));
            drawn.getMember("draw").execute(frame, frame, 0);
            var created = member(member(fakes, "log"), "created");
            drawn.getMember("cover").execute(instances(new double[] { order[0], 1 }, new double[] { order[1], 1 }), 2);
            var what = "first " + order[0];
            assertArrayEquals(new double[] { 0, 19 }, extentX(created.getArrayElement(0)), 1e-5, what + ": a moved 9");
            assertArrayEquals(new double[] { 24, 40 }, extentX(created.getArrayElement(2)), 1e-5, what + ": b moved 6");
        }
    }

    @Test
    void aNewbornThatHasDiedIsCoveredWhileItStillSwimsAndOneShrinkingAwayIsNot() {
        // Frames 50 ms apart, two ticks each. z is in frames 0 to 10; a newborn is in frames 10 and 11 only. At 1680 ms the
        // display is at about tick 23: z's death (tick 22) has been reached and the newborn's (tick 24) has not.
        var motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
        var matrices = page.eval("new Float32Array(16 * 8)");
        var written = page.eval("""
            (motion, matrices) => {
                const swim = new Float32Array(3 * 8), at = (id, x) => ({ id, x, y: 5, z: 5, type: 'PREY' });
                let next = 0, n = 0;
                for (let r = 0; 1000 + r * 1000 / 60 <= 1681; r++) {
                    const now = 1000 + r * 1000 / 60;
                    for (; 1000 + 50 * next <= now; next++) {
                        const entities = [at('a', 5)];
                        if (next <= 10) { entities.push(at('z', 25)); }
                        if (next === 10 || next === 11) { entities.push(at('newborn', 18)); }
                        motion.frame(entities, 1000 + 50 * next, 2 * next);
                    }
                    n = motion.write('PREY', now, matrices, swim, 1, 8);
                }
                return n;
            }""").execute(motion, matrices).asInt();
        assertEquals(3, written, "all three are drawn");
        assertEquals(1, motion.getMember("count").execute("PREY").asInt(), "one in the newest frame");
        assertEquals(2, motion.getMember("alive").execute("PREY").asInt(), "the newborn is still swimming");
        double newbornSize = matrices.getArrayElement(16 + 10).asDouble();
        assertEquals(18, matrices.getArrayElement(16 + 12).asDouble(), 1e-4, "it comes before the one shrinking away");
        assertTrue(newbornSize > 0 && newbornSize < 0.9, "and it is still growing in: " + newbornSize);
        assertEquals(25, matrices.getArrayElement(32 + 12).asDouble(), 1e-4);

        var fakes = page.eval(FAKES);
        var drawn = boxes.getMember("createEntityBoxes").execute(member(fakes, "deps"));
        var frame = byId(box("a", 0, 10, 2), box("b", 30, 40, 2));
        drawn.getMember("draw").execute(frame, frame, 0);
        drawn.getMember("cover").execute(matrices, motion.getMember("alive").execute("PREY"));
        var created = member(member(fakes, "log"), "created");
        assertArrayEquals(new double[] { 0, 18 }, extentX(created.getArrayElement(0)), 1e-4, "a reaches the newborn");
        assertArrayEquals(new double[] { 30, 40 }, extentX(created.getArrayElement(2)), 1e-9, "z is on its way out");
    }

    @Test
    void aLeafInOnlyOneOfTheTwoFramesIsDrawnAsItWasThereUntilTheOtherEndIsReached() {
        var fakes = page.eval(FAKES);
        var drawn = boxes.getMember("createEntityBoxes").execute(member(fakes, "deps"));
        var from = byId(box("parent", 0, 100, 1));
        var to = byId(box("left", 0, 40, 1), box("right", 60, 100, 1));
        var count = drawn.getMember("count");
        drawn.getMember("draw").execute(from, to, 0.0);
        assertEquals(1, count.execute().asInt(), "at the first frame only its leaf");
        drawn.getMember("draw").execute(from, to, 0.5);
        assertEquals(3, count.execute().asInt(), "between the two, both");
        drawn.getMember("draw").execute(from, to, 1.0);
        assertEquals(2, count.execute().asInt(), "at the second only its leaves");
        drawn.getMember("draw").execute(null, null, 0);
        assertEquals(0, count.execute().asInt(), "nothing carried: nothing drawn");
        assertEquals(member(member(fakes, "log"), "shown").getArraySize(),
                     member(member(fakes, "log"), "hidden").getArraySize(), "every outline shown was taken out again");
    }
}
