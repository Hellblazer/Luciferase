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
     * and a scene that logs what is created, shown, hidden and placed. {@code lastPlacement(o)} is the latest placement of o.
     */
    private static final String FAKES = """
        (() => {
            let size = 100;
            const log = { created: [], shown: [], hidden: [], placed: [] };
            const toggle = {
                checked: false,
                listeners: [],
                addEventListener(type, listener) { this.listeners.push([type, listener]); },
                set(checked) {
                    this.checked = checked;
                    for (const [type, listener] of this.listeners) { if (type === 'change') { listener({ target: this }); } }
                }
            };
            return {
                log, toggle,
                setWorldSize(value) { size = value; },
                lastPlacement(object) { return log.placed.filter(([o]) => o === object).map(([, p]) => p).pop(); },
                deps: {
                    toggle,
                    worldSize: () => size,
                    createLines: (color, opacity) => { const o = { color, opacity, visible: true }; log.created.push(o); return o; },
                    show: (o) => { log.shown.push(o); },
                    hide: (o) => { log.hidden.push(o); },
                    place: (o, placement) => { log.placed.push([o, placement]); }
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
        page.close();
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
    void theReachColourIsOrangeAndNotTheEntityBoxColour() {
        assertEquals(0xff7a00, boxes.getMember("REACH_COLOR").asInt());
        assertEquals(0xffffff, boxes.getMember("ENTITY_BOX_COLOR").asInt());
        assertNotEquals(boxes.getMember("ENTITY_BOX_COLOR").asInt(), boxes.getMember("REACH_COLOR").asInt());
    }

    // ---- createEntityBoxes: what is drawn, the reach toggle, what is cleared -----------------------------------------------

    private static final String ONE_BOX =
        "{\"entityBoxes\":[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":10,\"y\":10,\"z\":10},\"max\":{\"x\":20,\"y\":30,\"z\":40},\"r\":5}]}";

    private Value entityBoxes(Value host) {
        return call("createEntityBoxes", host.getMember("deps"));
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
        assertEquals(0xffffff, box.getMember("color").asInt());
        assertEquals(boxes.getMember("REACH_COLOR").asInt(), reach.getMember("color").asInt());
        var placedBox = host.getMember("lastPlacement").execute(box);
        var placedReach = host.getMember("lastPlacement").execute(reach);
        assertEquals(10.0, member(placedBox, "sx").asDouble());
        assertEquals(20.0, member(placedBox, "sy").asDouble());
        assertEquals(15.0, member(placedBox, "cx").asDouble());
        assertEquals(20.0, member(placedReach, "sx").asDouble(), "10 grown by 5 on each side");
        assertEquals(30.0, member(placedReach, "sy").asDouble());
        assertEquals(15.0, member(placedReach, "cx").asDouble(), "the same centre");
    }

    @Test
    void anUnboundedReachIsDrawnGrownByTheWorldSize() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        host.getMember("setWorldSize").execute(256);
        drawing.getMember("update").execute(json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":10,\"y\":10,\"z\":10},"
                                                 + "\"max\":{\"x\":20,\"y\":30,\"z\":40},\"rUnbounded\":true}]"));
        var reach = host.getMember("log").getMember("created").getArrayElement(1);
        assertEquals(10.0 + 2 * 256, member(host.getMember("lastPlacement").execute(reach), "sx").asDouble());
    }

    @Test
    void aBoxAroundOnePointIsDrawnAtAFractionOfTheWorldAndAtOneWhileTheWorldIsUnknown() {
        var host = page.eval(FAKES);
        var drawing = entityBoxes(host);
        var point = json("[{\"id\":\"a\",\"empty\":false,\"min\":{\"x\":5,\"y\":5,\"z\":5},\"max\":{\"x\":5,\"y\":5,\"z\":5},\"r\":0}]");
        drawing.getMember("update").execute(point);
        var box = host.getMember("log").getMember("created").getArrayElement(0);
        assertEquals(0.4, member(host.getMember("lastPlacement").execute(box), "sx").asDouble(), 1e-9,
                     "MIN_BOX_EDGE_FRACTION (0.004) of a world of 100");
        host.getMember("setWorldSize").execute(0);
        drawing.getMember("update").execute(point);
        assertEquals(1.0, member(host.getMember("lastPlacement").execute(box), "sx").asDouble(), "world not known: one");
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
        assertEquals(50.0, member(host.getMember("lastPlacement").execute(box), "sx").asDouble());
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
}
