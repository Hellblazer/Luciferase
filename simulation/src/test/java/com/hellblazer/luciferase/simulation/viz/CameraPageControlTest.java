/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How the camera page gets about: {@code predator-prey-camera-control.js}, and what the motion module tells it, run under
 * GraalJS ({@link PageScript}).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CameraPageControlTest {

    private static String run(String module, String export, String script) {
        try (var page = new PageScript()) {
            return page.eval(script).execute(page.module(module).getMember(export)).asString();
        }
    }

    private static final String CONTROL = "predator-prey-camera-control.js";

    @Test
    void keysFlyAlongTheViewAtOneSpeed() {
        assertEquals("true,false|null|0,0,-60|60,0,0|42,0,-42|0,60,0|null", run(CONTROL, "createFlight", """
            (createFlight) => {
                const flight = createFlight(), out = [];
                const say = () => {
                    const v = flight.velocity({ x: 0, y: 0, z: -1 }, { x: 1, y: 0, z: 0 }, 60);
                    out.push(v === null ? 'null' : [v.x, v.y, v.z].map((n) => Math.trunc(n) + 0).join());
                };
                out.push([flight.press('W'), flight.press('x')].join());
                flight.release('w'); say();
                flight.press('ArrowUp'); say();
                flight.releaseAll(); flight.press('d'); say();
                flight.press('w'); say();
                flight.releaseAll(); flight.press('e'); say();
                flight.press('q'); say();
                return out.join('|');
            }"""));
    }

    @Test
    void theCameraGlidesToTheAnimalStaysOnItAndStopsWhenItIsGone() {
        assertEquals("null|start 0|late true|gone null lost 1 id null", run(CONTROL, "createFollower", """
            (createFollower) => {
                let at = { x: 100, y: 0, z: 0 }, lost = 0;
                const target = { x: 0, y: 0, z: 0 }, out = [];
                const follower = createFollower({ positionOf: (id) => id === 5 ? at : null, onLost: () => lost++ });
                const step = (ms) => {
                    const by = follower.step(target, ms);
                    if (by !== null) { target.x += by.x; target.y += by.y; target.z += by.z; }
                    return by;
                };
                out.push(String(step(16)));
                follower.follow(5);
                step(0);
                out.push(`start ${target.x}`);
                for (let i = 0; i < 300; i++) { at = { x: at.x + 1, y: at.y, z: at.z }; step(16); }
                out.push(`late ${Math.abs(target.x - at.x) < 0.01}`);
                at = null;
                out.push(`gone ${step(16)} lost ${lost} id ${follower.id()}`);
                return out.join('|');
            }"""));
    }

    @Test
    void aClickMeansTheNearestAnimalOnItsRay() {
        assertEquals("2|3|null", run(CONTROL, "pick", """
            (pick) => {
                const each = (visit) => { visit(1, 0, 0, -90); visit(2, 1, 0, -30); visit(3, 53, 0, -50); visit(4, 0, 0, 20); };
                const o = { x: 0, y: 0, z: 0 }, s = Math.SQRT1_2;
                return [pick(o, { x: 0, y: 0, z: -1 }, each, 2), pick(o, { x: s, y: 0, z: -s }, each, 3),
                        pick(o, { x: 0, y: 1, z: 0 }, each, 2)].map(String).join('|');
            }"""));
    }

    @Test
    void theViewOfTheWholeWorldSendsTheCameraToTheBiggestGroup() {
        assertEquals("500|null", run(CONTROL, "busiest", """
            (busiest) => {
                const each = (visit) => {
                    visit(0, 0, 0, 0);
                    for (let i = 1; i < 4; i++) visit(i, 100 + i, 0, 0);
                    for (let i = 4; i < 9; i++) visit(i, 500, i, 0);
                };
                const at = busiest(each, 6);
                return `${at.x}|${busiest(() => {}, 6)}`;
            }"""));
    }

    @Test
    void theServerIsToldWhenTheCameraHasMovedAndNotTooOften() {
        assertEquals("true,false,false,true,false,true", run(CONTROL, "createReporter", """
            (createReporter) => {
                const reporter = createReporter({ everyMs: 50, distance: 1 });
                const at = (x) => ({ x, y: 0, z: 0 });
                const out = [reporter.due(at(0), 0), reporter.due(at(0.5), 100), reporter.due(at(5), 20), reporter.due(at(5), 100),
                             reporter.due(at(5), 1000)];
                reporter.reset();
                out.push(reporter.due(at(5), 1001));
                return out.join();
            }"""));
    }

    /** What is followed and clicked is what is drawn: not one still to appear, nor one that is shrinking away. */
    @Test
    void theMotionTellsWhereItDrewTheAnimals() {
        assertEquals("none null|both 1 at 0, 2|only 1, 2 null", run("predator-prey-grid-motion.js", "createEntityMotion", """
            (createEntityMotion) => {
                const motion = createEntityMotion(), out = [];
                const matrices = new Float32Array(160), swim = new Float32Array(30);
                const shown = () => { const ids = []; motion.shown((id) => ids.push(id)); return ids.sort().join(', ') || 'none'; };
                const entity = (id, x) => ({ id, x, y: 0, z: 0, type: 'PREY' });
                let now = 0, tick = 0;
                const play = (frames, entities) => {
                    for (let i = 0; i < frames; i++, now += 50) {
                        motion.frame(entities, now, tick++);
                        motion.write('PREY', now + 1, matrices, swim, 1);
                    }
                };
                out.push(`${shown()} ${motion.position(1)}`);
                play(20, [entity(1, 0), entity(2, 9)]);
                out.push(`both ${shown().replace(', 2', ` at ${motion.position(1).x}, 2`)}`);
                play(10, [entity(1, 0)]);
                out.push(`only ${shown()}, 2 ${motion.position(2)}`);
                return out.join('|');
            }"""));
    }
}
