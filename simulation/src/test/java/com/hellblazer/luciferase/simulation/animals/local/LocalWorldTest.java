// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.behavior.Ecology;

import java.util.*;

import static com.hellblazer.luciferase.simulation.animals.local.Behaviour.*;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalWorldTest {
    static final Vec3 P = new Vec3(10,10,10);
    static final Vec3 ZERO = new Vec3(0,0,0);
    static final Grid GRID = new Grid(ZERO,128,4);
    static final Decision WAIT = new Decision(null,0,0,0);

    static LocalWorld world(Behaviour b) {
        return new LocalWorld(GRID,42,Ecology.DEFAULT,b);
    }

    @Test void inputAndAutonomousAgentUseOneLegPath() throws Exception {
        try (var w = world(view -> new Decision(new Vec3(100,0,0),200,0,0))) {
            w.add(1,Kind.OTHER,P,0);
            w.add(2,Kind.OTHER,P,1);
            w.command(1,1,1,new Decision(new Vec3(100,0,0),200,0,0));
            w.runThrough(62);
            assertEquals(w.state(1),w.state(2));
            assertEquals(2,w.count(LocalWorld.Type.CROSS));
            w.command(2,63,1,new Decision(new Vec3(-1000,0,0),200,0,0));
            w.runThrough(202);
            assertEquals(0,w.position(1).x());
            assertEquals(30,w.position(2).x());
            assertEquals(2,w.count(LocalWorld.Type.END));
            assertTrue(w.pending().isEmpty());
            assertTrue(w.cancellations()>0);
        }
    }

    @Test void onePreyOneReplyPerAttemptOneMeal() throws Exception {
        try (var w = world(view -> view.self().kind()==Kind.HUNTER ? new Decision(null,0,0,3) : WAIT)) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.HUNTER,P,1);
            w.add(3,Kind.PREY,P,0);
            w.runThrough(50);
            assertTrue(w.alive(3));
            w.runThrough(51);
            assertFalse(w.alive(3));
            assertEquals(0,w.meals());
            w.runThrough(101);
            assertEquals(1,w.meals());
            assertEquals(2,w.count(LocalWorld.Type.RESULT));
        }
    }

    @Test void movingTargetInvalidatesPredictionAndStrikeKeepsOriginalPoint() throws Exception {
        try (var w = world(view -> new Decision(new Vec3(100,0,0),300,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,new Vec3(18,10,10),0);
            w.command(1,20,2,new Decision(new Vec3(0,100,0),200,0,0));
            w.runThrough(140);
            assertTrue(w.alive(2));
            assertEquals(0,w.count(LocalWorld.Type.CONTACT));
        }
        try (var w = world(view -> new Decision(null,0,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,P,0);
            w.command(1,2,1,new Decision(new Vec3(200,0,0),100,0,0));
            w.runThrough(101);
            assertEquals(1,w.meals());
        }
    }

    @Test void endpointContactPrecedesExpiryAndPushCanInvalidateNextLeg() throws Exception {
        try (var w = world(view -> new Decision(new Vec3(100,0,0),50,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,new Vec3(16,10,10),0);
            w.runThrough(51);
            assertEquals(1,w.count(LocalWorld.Type.CONTACT));
            var strike = w.pending().stream().filter(i -> i.payload().type()==LocalWorld.Type.STRIKE)
                          .findFirst().orElseThrow().payload().attempt();
            assertEquals(new Vec3(15,10,10),strike.point());
            w.push(1,52,2,new Vec3(100,0,0),200);
            w.runThrough(151);
            assertTrue(w.alive(2));
            assertEquals(0,w.meals());
            assertEquals(Boolean.FALSE,w.results.get(strike));
            assertTrue(w.settled.contains(strike));
        }
    }

    @Test void reservedChildSurvivesParentAndRetries() throws Exception {
        try (var w = world(view -> WAIT)) {
            w.add(1,Kind.HUNTER,P,0);
            w.energy(1,Energy.hunter(1900000,Ecology.DEFAULT,0,true));
            w.runThrough(50);
            assertEquals(1,w.reservations().size());
            var birth = w.reservations().getFirst();
            assertEquals(birth.share(),w.energy(1).balance());
            retry(w,LocalWorld.Type.BORN);
            w.die(1,51);
            w.runThrough(100);
            assertFalse(w.alive(1));
            assertTrue(w.alive(birth.child()));
            assertEquals(1,w.births());
            assertEquals(birth.share(),w.energy(birth.child()).balance());
        }
    }

    @Test void zeroCreditCannotCancelDueStarvation() throws Exception {
        var rules = new Ecology(150,.5f,0,1500000,2000000,1700000,0,0,45);
        try (var w = new LocalWorld(GRID,42,rules,v -> new Decision(null,0,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,P,0);
            w.energy(1,new Energy(101,1,0));
            w.runThrough(101);
            assertFalse(w.alive(1));
            assertEquals(1,w.count(LocalWorld.Type.STARVE));
        }
    }

    @Test void mealOnExhaustionSavesHunterAndTriggersOneBirthCheck() throws Exception {
        try (var w = world(view -> new Decision(null,0,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,P,0);
            w.energy(1,new Energy(101,1,0));
            w.runThrough(101);
            assertTrue(w.alive(1));
            assertEquals(1,w.meals());
            assertEquals(3,w.checks(1));
        }
    }

    private static void retry(LocalWorld w, LocalWorld.Type type) {
        var item = w.pending().stream().filter(i->i.payload().type()==type).findFirst().orElseThrow();
        w.agenda.post(new Agenda.Item<>(item.time(),item.phase(),item.target(),
            new Agenda.Key(-1,item.phase(),1),item.payload()));
    }

    @Test void duplicatedStrikeAndReplyCannotFeedTwice() throws Exception {
        try (var w = world(v -> new Decision(null,0,0,2))) {
            w.add(1,Kind.HUNTER,P,1);
            w.add(2,Kind.PREY,P,0);
            w.runThrough(2);
            retry(w,LocalWorld.Type.STRIKE);
            w.runThrough(52);
            retry(w,LocalWorld.Type.RESULT);
            w.runThrough(101);
            assertEquals(1,w.meals());
            assertEquals(2,w.count(LocalWorld.Type.STRIKE));
            assertEquals(2,w.count(LocalWorld.Type.RESULT));
        }
    }

    @Test void mealAndTimerCheckOnce() throws Exception {
        try (var w = world(v -> new Decision(null,0,0,2))) {
            w.add(1,Kind.HUNTER,P,50);
            w.energy(1,Energy.hunter(1300000,Ecology.DEFAULT,0,true));
            w.add(2,Kind.PREY,P,0);
            w.runThrough(150);
            assertEquals(3,w.checks(1));
            assertEquals(1,w.reservations().size());
            assertEquals(1,w.meals());
            w.runThrough(200);
            assertEquals(1,w.births());
        }
    }

    @Test void trueRestAndExhaustion() throws Exception {
        try (var w = world(v -> new Decision(null,0,10,0))) {
            w.add(1,Kind.OTHER,P,1);
            w.add(2,Kind.HUNTER,P,0);
            w.energy(2,new Energy(3,2,0));
            w.runThrough(22);
            assertFalse(w.alive(2));
            assertEquals(3,w.count(LocalWorld.Type.DECIDE));
            assertEquals(P,w.position(1));
            assertEquals(31,w.pending().getFirst().time());
        }
    }

    @Test void autonomousTraceIsIndependentOfSetupOrder() throws Exception {
        try (var left = world(Behaviour.demo()); var right = world(Behaviour.demo())) {
            for (int i=1;i<=30;i++) {
                add(left,i);
                add(right,31-i);
            }
            left.runThrough(500);
            right.runThrough(175);
            right.runThrough(500);
            assertEquals(left.trace(),right.trace());
            assertEquals(left.pending(),right.pending());
            assertTrue(left.count(LocalWorld.Type.DECIDE)>30);
            for (int i=1;i<=30;i++) if (left.alive(i)) assertEquals(left.state(i),right.state(i));
        }
    }

    private static void add(LocalWorld w,int i) {
        w.add(i,i%5==0 ? Kind.HUNTER : Kind.PREY,new Vec3(10+3*i,12+i%3,8),1);
    }

    @Test void occupiedChildIdUsesFreshStableIdentity() throws Exception {
        var rules = new Ecology(150,.5f,1,100,200,150,0,1,45);
        try (var w = new LocalWorld(GRID,42,rules,v -> WAIT)) {
            long occupied = LocalWorld.childId(1,1);
            w.add(1,Kind.PREY,P,0);
            w.add(occupied,Kind.OTHER,P,0);
            w.runThrough(50);
            long child = w.reservations().getFirst().child();
            assertNotEquals(occupied,child);
            w.runThrough(100);
            assertTrue(w.alive(child));
            assertTrue(w.alive(occupied));
        }
    }

    @Test void satiatedHunterDoesNotCapture() throws Exception {
        try (var w = world(Behaviour.demo())) {
            w.add(1,Kind.HUNTER,P,1);
            w.energy(1,Energy.hunter(1600000,Ecology.DEFAULT,0,true));
            w.add(2,Kind.PREY,P,0);
            w.runThrough(55);
            assertTrue(w.alive(2));
            assertEquals(0,w.count(LocalWorld.Type.STRIKE));
        }
    }

    @Test void retryCannotReorderTheWinner() throws Exception {
        Behaviour hunt = v -> new Decision(null,0,0,3);
        try (var a = new LocalWorld(GRID,1,Ecology.DEFAULT,hunt);
             var b = new LocalWorld(GRID,1,Ecology.DEFAULT,hunt)) {
            for (var w : List.of(a,b)) {
                w.add(1,Kind.HUNTER,P,1);
                w.add(2,Kind.HUNTER,P,1);
                w.add(3,Kind.PREY,P,0);
                w.runThrough(2);
            }
            for (var item : b.pending()) {
                if (item.payload().type()==LocalWorld.Type.STRIKE && item.payload().attempt().hunter()==1) {
                    b.agenda.post(new Agenda.Item<>(item.time(),item.phase(),item.target(),
                        new Agenda.Key(-1,item.phase(),1),item.payload()));
                }
            }
            a.runThrough(101);
            b.runThrough(101);
            assertEquals(3,b.count(LocalWorld.Type.STRIKE));
            assertEquals(1,b.meals());
            assertEquals(a.results,b.results);
            assertEquals(a.energy(1),b.energy(1));
        }
    }

    @Test void signedZeroIsStationary() throws Exception {
        try (var w = world(v -> new Decision(new Vec3(-0.0,0,0),50,0,0))) {
            w.add(1,Kind.HUNTER,P,1);
            long resting = w.energy(1).rate();
            w.runThrough(5);
            assertEquals(resting,w.energy(1).rate());
        }
    }
}
