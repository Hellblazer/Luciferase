// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Decision;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Kind;
import com.hellblazer.luciferase.simulation.animals.local.LocalWorld.Type;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static com.hellblazer.luciferase.simulation.animals.local.LocalWorldTest.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalSaveTest {
    private static void compareContinuation(LocalWorld original, long through) throws Exception {
        int prefix = original.trace().size();
        byte[] save = original.save();
        try (var restored = LocalWorld.load(save)) {
            assertArrayEquals(save, restored.save());
            assertEquals(original.pending(), restored.pending());
            original.runThrough(through);
            restored.runThrough(through);
            var trace = original.trace();
            assertTrue(trace.size() > prefix);
            assertEquals(trace.subList(prefix, trace.size()), restored.trace());
            assertArrayEquals(original.save(), restored.save());
        }
    }

    @Test void strikeKeepsItsPointAfterTurnAndReplySurvivesReload() throws Exception {
        try (var w = world(Behaviour.demo())) {
            w.add(1, Kind.HUNTER, P, 0);
            w.add(2, Kind.PREY, P, 0);
            w.command(1, 1, 1, new Decision(null, 0, 0, 2));
            w.push(2, 2, 1, new Vec3(200, 0, 0), 100);
            w.runThrough(1);
            compareContinuation(w, 20);
            assertNotEquals(P, w.position(1));
            assertEquals(P, w.pending().stream().filter(i -> i.payload().type() == Type.STRIKE)
                             .findFirst().orElseThrow().payload().attempt().point());
            compareContinuation(w, 51);
            assertFalse(w.alive(2));
            compareContinuation(w, 102);
            assertEquals(1, w.meals());
        }
    }

    @Test void targetTurnStillCancelsFollowersContact() throws Exception {
        try (var w = world(Behaviour.demo())) {
            w.add(1, Kind.HUNTER, P, 0);
            w.add(2, Kind.PREY, new Vec3(18, 10, 10), 0);
            w.command(1, 1, 1, new Decision(new Vec3(100, 0, 0), 300, 0, 2));
            w.push(2, 20, 2, new Vec3(0, 100, 0), 200);
            w.runThrough(10);
            assertTrue(w.pending().stream().anyMatch(i -> i.payload().type() == Type.CONTACT));
            compareContinuation(w, 140);
            assertEquals(0, w.count(Type.CONTACT));
        }
    }

    @Test void debitedBirthOutlivesParentAndIsDeliveredOnce() throws Exception {
        try (var w = world(Behaviour.demo())) {
            w.add(1, Kind.HUNTER, P, 0);
            w.energy(1, Energy.hunter(1_900_000, Ecology.DEFAULT, 0, true));
            w.die(1, 51);
            w.runThrough(52);
            assertFalse(w.alive(1));
            var child = w.reservations().getFirst();
            compareContinuation(w, 100);
            assertEquals(child.share(), w.energy(child.child()).balance());
            compareContinuation(w, 105);
            assertEquals(1, w.births());
        }
    }

    @Test void missingStrikeIsDetectedEvenAfterHunterDeath() throws Exception {
        for (boolean retired : new boolean[]{false,true}) {
            try (var w=world(Behaviour.demo())) {
                w.add(1,Kind.HUNTER,P,0);
                w.add(2,Kind.PREY,P,0);
                w.command(1,1,1,new Decision(null,0,0,2));
                if (retired) w.die(1,2);
                w.runThrough(3);
                var strike=w.pending().stream().filter(i -> i.payload().type()==Type.STRIKE)
                            .findFirst().orElseThrow();
                try (var copy=LocalWorld.load(w.save())) {
                    copy.runThrough(102);
                    assertFalse(copy.alive(2));
                }
                assertTrue(w.agenda.cancel(strike.key()));
                var broken=w.save();
                assertThrows(IOException.class,()->LocalWorld.load(broken));
            }
        }
    }

    @Test void rejectsDamagedAndIncompleteInventories() throws Exception {
        try (var w = world(Behaviour.demo())) {
            w.add(1, Kind.HUNTER, P, 1);
            var json = new ObjectMapper();
            var save = (ObjectNode) json.readTree(w.save());
            var inventory = (ObjectNode) save.get("inventory");
            inventory.put("seed", 999);
            assertThrows(IOException.class, () -> LocalWorld.load(json.writeValueAsBytes(save)));
            inventory.put("seed", w.seed);
            assertNotNull(inventory.remove("pending"));
            assertThrows(IOException.class, () -> LocalWorld.load(json.writeValueAsBytes(save)));
            w.agents.get(1L).timers.remove(Type.CHECK);
            byte[] badLink = w.save();
            assertThrows(IOException.class, () -> LocalWorld.load(badLink));
        }
    }
}
