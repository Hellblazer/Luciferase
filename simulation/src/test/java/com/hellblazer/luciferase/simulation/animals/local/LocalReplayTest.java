// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.behavior.Ecology;

import java.util.*;

import static com.hellblazer.luciferase.simulation.animals.local.Behaviour.*;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalReplayTest {
    private final Grid grid = new Grid(new Vec3(0,0,0),128,3);
    private final Vec3 here = new Vec3(15,3,4);
    private final Decision go = new Decision(new Vec3(10,0,0),400,0,0);

    private LocalWorld scene() {
        var w = new LocalWorld(grid,17,Ecology.DEFAULT,Behaviour.demo());
        w.add(1,Kind.OTHER,here,0);
        return w;
    }

    @Test void heldFrameCannotChangeOnTurnAndReplayDoesNotReadWallTime() throws Exception {
        try (var w=scene(); var replay=scene()) {
            w.command(1,10,1,go);
            w.runThrough(60);
            var held = w.frame();
            w.record(LocalWorld.Source.OVERLOAD,"late camera",73);
            w.record(LocalWorld.Source.TIMEOUT,"observer",8);
            w.record(LocalWorld.Source.FAILURE,"camera offline",0);
            w.record(LocalWorld.Source.MODE,"strict",0);
            w.push(2,71,1,new Vec3(-10,0,0),90);
            w.runThrough(180);
            assertEquals(60,held.time());
            assertEquals(15.5,held.agents().getFirst().position().x());
            assertThrows(UnsupportedOperationException.class,()->held.agents().clear());
            replay.replay(w.inputs(),180);
            assertEquals(w.trace(),replay.trace());
            assertEquals(w.inputs(),replay.inputs());
            assertEquals(w.frame(),replay.frame());
            assertTrue(replay.strict());
        }
    }

    @Test void loadRebuildsPendingInputOnce() throws Exception {
        try (var w=scene()) {
            w.command(1,10,1,go);
            w.runThrough(2);
            try (var copy=LocalWorld.load(w.save())) {
                assertEquals(w.inputs(),copy.inputs());
                w.runThrough(410);
                copy.runThrough(410);
                assertEquals(w.trace(),copy.trace());
                assertEquals(1,copy.count(LocalWorld.Type.COMMAND));
                assertEquals(w.frame(),copy.frame());
            }
        }
    }

    @Test void waitingBodyReloadsAtSourceEvenThoughItsPointIsAcrossTheFace() throws Exception {
        try (var w=scene()) {
            long source = grid.key(here);
            w.command(1,10,1,go);
            w.runThrough(160);
            w.hold(1,source,.5);
            assertNotEquals(source,w.state(1).geometric());
            try (var copy = LocalWorld.load(w.save())) {
                assertEquals(w.state(1),copy.state(1));
                assertEquals(source,copy.state(1).holding());
                copy.runThrough(500);
                assertEquals(16.5,copy.position(1).x());
                assertTrue(copy.pending().isEmpty());
            }
        }
    }

    @Test void cannotSaveUnknownBehaviourOrReadmitOldInput() throws Exception {
        try (var w = new LocalWorld(grid,1,Ecology.DEFAULT,v -> go)) {
            assertThrows(java.io.IOException.class,w::save);
        }
        try (var w=scene()) {
            w.command(1,10,1,go);
            w.runThrough(20);
            assertThrows(IllegalArgumentException.class,()->w.command(1,30,1,go));
            assertEquals(1,w.inputs().size());
        }
    }
}
