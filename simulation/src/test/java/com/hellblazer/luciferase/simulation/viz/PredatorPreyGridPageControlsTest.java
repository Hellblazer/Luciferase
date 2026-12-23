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
 * The switches and buttons of the demo page (Luciferase-rfxk9): {@code predator-prey-grid-controls.js} under GraalJS
 * ({@link PageScript}) with fakes. {@link PredatorPreyGridStatusTest} checks as text that the page script uses them.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageControlsTest {

    private PageScript page;
    private Value controls;

    @BeforeEach
    void open() {
        page = new PageScript();
        controls = page.module("predator-prey-grid-controls.js");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    /** Runs {@code script}, a function of the module that returns an array, and gives its elements as text. */
    private String run(String script) {
        var result = page.eval(script).execute(controls);
        var text = new StringBuilder();
        for (long i = 0; i < result.getArraySize(); i++) {
            text.append(i == 0 ? "" : " | ").append(result.getArrayElement(i).asString());
        }
        return text.toString();
    }

    /** A checkbox with {@code click()} that changes it and tells its listeners, and a list of scene objects. */
    private static final String SCENE = """
        const checkbox = { checked: true, listeners: [], addEventListener(type, l) { this.listeners.push([type, l]); },
                           click() { this.checked = !this.checked;
                                     for (const [type, l] of this.listeners) { if (type === 'change') { l({ target: this }); } } } };
        let list = [];
        const make = (n) => Array.from({ length: n }, () => ({ visible: true }));
        const seen = () => list.map((o) => o.visible ? '1' : '0').join('');
        const out = [];
        """;

    @Test
    void theLeafOutlinesNeedTheirOwnSwitchAndTheShowBoxesCheckbox() {
        assertEquals("11 | false 00 | 00 | 00 | true 11 | 00 | 11 | false 00 | 00 | 00", run("(c) => {" + SCENE + """
            list = make(2);
            const layer = c.createLayerSwitch({ showToggle: checkbox, objects: () => list });
            out.push(seen());
            out.push(layer.flip() + ' ' + seen());      // B hides
            checkbox.click(); out.push(seen());         // Show boxes off
            checkbox.click(); out.push(seen());         // and on again: B still says hidden
            out.push(layer.flip() + ' ' + seen());      // B shows
            checkbox.click(); out.push(seen());         // Show boxes off hides them
            checkbox.click(); out.push(seen());         // on restores them
            checkbox.click();
            out.push(layer.flip() + ' ' + seen());      // B while the boxes are hidden
            out.push(seen());
            checkbox.click(); out.push(seen());         // Show boxes on: B's choice holds
            return out;
        }"""));
    }

    @Test
    void outlinesRebuiltAfterASplitOrACollapseKeepWhatTheSwitchesSay() {
        assertEquals("11 | 000 | 000 | 11 | 0000", run("(c) => {" + SCENE + """
            const layer = c.createLayerSwitch({ showToggle: checkbox, objects: () => list });
            const rebuild = (n) => { list = make(n); list.forEach(layer.apply); return seen(); };
            out.push(rebuild(2));
            layer.flip(); out.push(rebuild(3));                    // hidden by B
            layer.flip(); checkbox.click(); out.push(rebuild(3));  // hidden by Show boxes
            checkbox.click(); out.push(rebuild(2));
            layer.flip(); out.push(rebuild(4));
            return out;
        }"""));
    }

    @Test
    void theSpheresAndTheirLabelsStartHiddenAndARebuildKeepsTheSwitch() {
        assertEquals("00 | 000 | true 111 | 1111 | false 0000 | 00", run("(c) => {" + SCENE + """
            const layer = c.createLayerSwitch({ visible: false, objects: () => list });
            const rebuild = (n) => { list = make(n); list.forEach(layer.apply); return seen(); };
            out.push(rebuild(2));
            out.push(rebuild(3));
            out.push(layer.flip() + ' ' + seen());
            out.push(rebuild(4));
            out.push(layer.flip() + ' ' + seen());
            out.push(rebuild(2));
            return out;
        }"""));
    }

    @Test
    void theGridSwitchWorksBeforeThereIsAWorldAndTheGridAndItsOutlineStayTogether() {
        assertEquals("false | 00 | true 11 | false 00 | 00", run("(c) => {" + SCENE + """
            const layer = c.createLayerSwitch({ objects: () => list });
            const build = () => { list = make(2); list.forEach(layer.apply); return seen(); };
            out.push(String(layer.flip()));              // clicked before the first bubble message
            out.push(build());                           // the grid is made hidden
            out.push(layer.flip() + ' ' + seen());
            out.push(layer.flip() + ' ' + seen());
            out.push(build());                           // a new world size keeps it hidden
            return out;
        }"""));
    }

    @Test
    void aKeyAsksOnceAndNotWithAModifierOrForTheKeysThatWorkAFocusedControl() {
        assertEquals("spheres,spheres,boundaries,boundaries,boxes,boxes | held: null,null,null"
                     + " | ctrl: null meta: null alt: null shift: boxes | null,null,null,null"
                     + " | on a checkbox: boxes on a button: boundaries",
                     run("""
            (c) => {
                const ask = (key, extra) => String(c.keyCommand(Object.assign({ key }, extra)));
                const shifted = { shiftKey: true };
                return [
                    ['s', 'S', 'b', 'B', 'x', 'X'].map((k) => ask(k)).join(),
                    'held: ' + ['s', 'b', 'x'].map((k) => ask(k, { repeat: true })).join(),
                    'ctrl: ' + ask('x', { ctrlKey: true }) + ' meta: ' + ask('s', { metaKey: true })
                    + ' alt: ' + ask('b', { altKey: true }) + ' shift: ' + ask('X', shifted),
                    [' ', 'Enter', 'ArrowLeft', 'q'].map((k) => ask(k)).join(),
                    'on a checkbox: ' + ask('x', { target: { type: 'checkbox' } })
                    + ' on a button: ' + ask('b', { target: { type: 'submit' } })
                ];
            }"""));
    }

    @Test
    void resettingTheViewSpendsTheDragsMomentumSoTheCameraStaysWhereItIsPut() {
        assertEquals("200,400,600 | 10,20,30 | 200,400,600 | true | 7,400,600", run("""
            (c) => {
                const vector = () => ({ at: [7, 400, 600],
                                        fromArray(a) { this.at = [...a]; return this; },
                                        multiplyScalar(s) { this.at = this.at.map((v) => v * s); return this; } });
                const camera = { position: vector() };
                // As OrbitControls: an update applies what is left of a drag, a part of it while damping.
                const orbit = { enableDamping: true, left: 1000, target: vector(),
                                update() {
                                    const take = this.enableDamping ? this.left * 0.05 : this.left;
                                    camera.position.at[0] += take;
                                    this.left -= take;
                                } };
                c.resetView(camera, orbit, { position: [2, 4, 6], target: [0.1, 0.2, 0.3] }, 100);
                const placed = camera.position.at.join();
                orbit.update(); orbit.update();
                const after = camera.position.at.join();
                const unknown = { position: vector() };
                c.resetView(unknown, orbit, { position: [2, 4, 6], target: [0, 0, 0] }, 0);
                return [placed, orbit.target.at.join(), after, String(orbit.enableDamping), unknown.position.at.join()];
            }"""));
    }

    /** Two recorders' buttons, the badge and clock, and timers that run when the test says. */
    private static final String RECORDERS = """
        const button = (display) => ({ disabled: false, style: { display } });
        const buttons = { canvas: { record: button(''), stop: button('') }, window: { record: button(''), stop: button('') } };
        const status = { style: { display: '' } };
        const time = { textContent: '00:00' };
        let at = 1000, timers = new Map(), made = 0;
        const panel = c.createRecordingPanel({ buttons, status, time, now: () => at,
            setTimer: (f) => { timers.set(++made, f); return made; }, clearTimer: (id) => timers.delete(id) });
        const pass = (ms) => { at += ms; timers.forEach((f) => f()); };
        const shows = (n) => (buttons[n].record.style.display || '-') + '/' + (buttons[n].stop.style.display || '-')
                             + (buttons[n].record.disabled ? ' disabled' : '');
        const badge = () => (status.style.display || '-') + ' ' + time.textContent + ' timers ' + timers.size;
        const out = [];
        """;

    @Test
    void aRecorderSwapsItsButtonsAndShowsTheBadgeUntilItIsStopped() {
        assertEquals("-/- disabled | none/inline-block | block 00:00 timers 1 | block 01:05 timers 1"
                     + " | inline-block/none | none 00:00 timers 0 | none 00:00 timers 0", run("(c) => {" + RECORDERS + """
            panel.starting('canvas'); out.push(shows('canvas'));
            panel.started('canvas'); out.push(shows('canvas')); out.push(badge());
            pass(65000); out.push(badge());
            panel.stopped('canvas'); out.push(shows('canvas')); out.push(badge());
            panel.stopped('canvas'); out.push(badge());     // the Stop button, then the recorder's own stop
            return out;
        }"""));
    }

    @Test
    void stoppingOneRecorderLeavesTheOtherRecordingWithItsClock() {
        assertEquals("block 00:10 timers 1 | inline-block/none none/inline-block | block 00:13 timers 1"
                     + " | none 00:00 timers 0 | block 00:00 timers 1", run("(c) => {" + RECORDERS + """
            panel.started('canvas'); pass(10000);
            panel.started('window'); out.push(badge());
            panel.stopped('canvas'); out.push(shows('canvas') + ' ' + shows('window'));
            pass(3000); out.push(badge());
            panel.stopped('window'); out.push(badge());
            pass(9000); panel.started('window'); out.push(badge());     // a new recording counts from nothing
            return out;
        }"""));
    }

    @Test
    void aRecorderThatIsStartingCannotBeAskedAgainAndOneThatFailsGivesItsButtonBack() {
        assertEquals("-/- disabled | inline-block/none | - 00:00 timers 0", run("(c) => {" + RECORDERS + """
            panel.starting('window'); out.push(shows('window'));
            panel.failed('window'); out.push(shows('window')); out.push(badge());
            return out;
        }"""));
    }
}
