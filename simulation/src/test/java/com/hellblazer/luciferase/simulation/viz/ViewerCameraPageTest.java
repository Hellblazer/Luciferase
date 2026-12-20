/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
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
 * {@code viewer-camera.js} under GraalJS (Luciferase-x1was): the camera voxel-viewer.html starts from and the wiring
 * that keeps the SceneManager, and so the server, in step with the user's orbit. The page used to register with
 * eye == lookAt == (0,0,0), a view with no direction, which the server refuses. The renderer, the SceneManager and
 * the orbit controls are fakes; {@code VoxelRenderer.onCameraChange} is {@code observeCamera} over the real
 * controls, so the same function runs here over a stand-in.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ViewerCameraPageTest {

    private PageScript page;
    private Value camera;

    @BeforeEach
    void open() {
        page = new PageScript();
        camera = page.module("viewer-camera.js");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private double world(String raw) {
        var arg = raw == null ? page.eval("undefined") : page.eval("(" + raw + ")");
        return camera.getMember("parseWorldSize").execute(arg).asDouble();
    }

    @Test
    void worldSize_missingOrBad_fallsBackTo1024() {
        assertEquals(1024.0, world(null));
        assertEquals(1024.0, world("null"));
        assertEquals(1024.0, world("''"));
        assertEquals(1024.0, world("'0'"), "zero made eye == lookAt == the origin");
        assertEquals(1024.0, world("'-5'"));
        assertEquals(1024.0, world("'abc'"), "NaN would pass the server's equality check and send nulls");
        assertEquals(1024.0, world("'NaN'"));
        assertEquals(1024.0, world("'Infinity'"));
        assertEquals(1024.0, camera.getMember("DEFAULT_WORLD_SIZE").asDouble());
    }

    @Test
    void worldSize_good_isKept() {
        assertEquals(2048.0, world("'2048'"));
        assertEquals(512.0, world("512"));
        assertEquals(0.5, world("'0.5'"));
    }

    @Test
    void initialCamera_looksAtTheCentreFromOutsideTheWorld() {
        var cam = camera.getMember("initialCamera").execute(1024);

        assertEquals(512.0, cam.getMember("lookAt").getMember("x").asDouble());
        assertEquals(512.0, cam.getMember("lookAt").getMember("z").asDouble());
        assertEquals(512.0, cam.getMember("eye").getMember("x").asDouble());
        assertEquals(1024 * 1.8, cam.getMember("eye").getMember("z").asDouble(), 1e-9);
        assertEquals(1.0, cam.getMember("up").getMember("y").asDouble());
    }

    @Test
    void initialCamera_hasADirectionForEveryWorldSizeTheParserCanReturn() {
        var probe = page.eval("""
            (cam) => ['2048', '1', '0.001', '0', '-1', 'x', 'NaN', 'Infinity', null, undefined, ''].map((raw) => {
                const c = cam.initialCamera(cam.parseWorldSize(raw));
                return c.eye.x !== c.lookAt.x || c.eye.y !== c.lookAt.y || c.eye.z !== c.lookAt.z;
            }).every(Boolean)
            """);
        assertTrue(probe.execute(camera).asBoolean(), "eye must differ from lookAt, or the server refuses the viewport");
    }

    private static final String FAKES = """
        (() => {
            const calls = { setCamera: [], syncCamera: [] };
            const listeners = {};
            const cam = { position: { x: 1, y: 2, z: 3 }, up: { x: 0, y: 1, z: 0 } };
            const controls = { target: { x: 4, y: 5, z: 6 }, addEventListener(name, fn) { listeners[name] = fn; } };
            return {
                calls, cam, controls, listeners,
                sceneManager: { setCamera: (e, l, u) => calls.setCamera.push({ e, l, u }) },
                voxelRenderer: (observe) => ({
                    syncCamera: (e, l, u) => calls.syncCamera.push({ e, l, u }),
                    onCameraChange: (listener) => observe(controls, cam, listener)
                })
            };
        })()
        """;

    @Test
    void wireCamera_givesBothTheSameStartingCamera_andForwardsOrbitMoves() {
        var fakes = page.eval(FAKES);
        var renderer = fakes.getMember("voxelRenderer").execute(camera.getMember("observeCamera"));

        camera.getMember("wireCamera").execute(fakes.getMember("sceneManager"), renderer, 1024);

        var calls = fakes.getMember("calls");
        assertEquals(1, calls.getMember("setCamera").getArraySize(), "the SceneManager gets the starting camera");
        assertEquals(1, calls.getMember("syncCamera").getArraySize(), "the renderer gets the same one");
        var start = calls.getMember("setCamera").getArrayElement(0);
        assertNotEquals(start.getMember("e").getMember("z").asDouble(), start.getMember("l").getMember("z").asDouble(),
                        "the starting camera has a direction");
        assertEquals(start.getMember("e").getMember("z").asDouble(),
                     calls.getMember("syncCamera").getArrayElement(0).getMember("e").getMember("z").asDouble());

        // The user orbits: the stand-in controls fire 'change' after the camera has moved.
        page.eval("(f) => { f.cam.position.x = 100; f.cam.position.y = 200; f.cam.position.z = 300; f.controls.target.x = 7; f.listeners.change(); }")
            .execute(fakes);

        assertEquals(2, calls.getMember("setCamera").getArraySize(), "the move reached the SceneManager");
        var moved = calls.getMember("setCamera").getArrayElement(1);
        assertEquals(100.0, moved.getMember("e").getMember("x").asDouble());
        assertEquals(300.0, moved.getMember("e").getMember("z").asDouble());
        assertEquals(7.0, moved.getMember("l").getMember("x").asDouble());
        assertEquals(6.0, moved.getMember("l").getMember("z").asDouble());
    }

    @Test
    void observeCamera_handsOutCopies_notTheLiveObjects() {
        var fakes = page.eval(FAKES);
        var seen = page.eval("[]");
        var push = page.eval("(seen) => (e, l, u) => seen.push(e)").execute(seen);
        camera.getMember("observeCamera").execute(fakes.getMember("controls"), fakes.getMember("cam"), push);

        page.eval("(f) => f.listeners.change()").execute(fakes);
        page.eval("(f) => { f.cam.position.x = 999; }").execute(fakes);

        assertEquals(1.0, seen.getArrayElement(0).getMember("x").asDouble(),
                     "a later camera move must not change what an earlier listener received");
    }
}
