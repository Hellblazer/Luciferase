// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;

import java.util.*;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import static com.hellblazer.luciferase.simulation.animals.local.Behaviour.*;
import com.hellblazer.luciferase.simulation.behavior.Ecology;

class PartitionTrialTest {
    private static final Vec3 ZERO = new Vec3(0,0,0);
    private static final Grid GRID = new Grid(ZERO,512,4);
    private static final Vec3 EYE = new Vec3(243,240,240);
    private static final double REACH = 84;
    private static final long S = 50;

    private static Copy copy(long id,long epoch,long generation,long date,Vec3 p,Vec3 v) {
        return new Copy(id,epoch+10,epoch,generation,generation,date,
                        new Leg(p,v,date,date+200,generation,List.of()));
    }

    @Test void completedDecisionsMatchFullHistoryWithDifferentPeerLeads() throws Exception {
        List<Copy> changes = new ArrayList<>();
        var random = new Random(97);
        for (int id=1;id<=40;id++) {
            var p = new Vec3(random.nextDouble(258,490),240,240);
            changes.add(copy(id,1,1,0,p,new Vec3(-330,0,0)));
        }
        for (int id=1;id<=20;id++) {
            var p = changes.get(id-1).leg().at(100);
            changes.add(copy(id,1,2,100,p,new Vec3(200,0,0)));
        }
        changes.add(copy(41,1,1,120,new Vec3(261,242,240),ZERO));
        changes.add(copy(41,2,2,170,new Vec3(261,242,240),ZERO));
        changes.add(new Copy(41,12,2,3,3,210,null));
        for (int trial=0;trial<8;trial++) {
            var publisher = new BandPublisher(GRID,Map.of(1L,List.of(GRID.key(EYE))),REACH,2,330,S);
            changes.forEach(publisher::replace);
            var view = new DatedView(GRID,S);
            try (var oracle=player(); var peer=player()) {
                int commands=0;
                for (long time : new long[]{1,51,101,149,150,170,219,220,259,260,310}) {
                    long lead = trial==0 ? 0 : random.nextInt(180);
                    var messages = new ArrayList<>(publisher.drain(1,Math.max(0,time-S)+lead));
                    messages.addAll(List.copyOf(messages));
                    Collections.shuffle(messages,random);
                    messages.forEach(view::admit);
                    var expected = PartitionReference.read(changes,time,S,EYE,REACH,Set.of());
                    var actual = view.observe(time,EYE,REACH,Set.of());
                    String at = "trial "+trial+" at "+time;
                    assertEquals(expected,actual,at);
                    var decision = decide(time,commands,actual);
                    var reference = decide(time,commands,expected);
                    assertEquals(reference,decision,at);
                    issue(oracle,++commands,time,reference);
                    issue(peer,commands,time,decision);
                    assertEquals(oracle.trace(),peer.trace(),at);
                    assertEquals(oracle.frame(),peer.frame(),at);
                }
                assertEquals(commands,peer.count(LocalWorld.Type.COMMAND));
            }
        }
    }

    private static LocalWorld player() {
        var world = new LocalWorld(GRID,97,Ecology.DEFAULT,Behaviour.demo());
        world.add(99,Kind.PREY,EYE,0);
        return world;
    }

    // A stationary sensor steers a local player. No sensor can inspect a peer's present state.
    private static Decision decide(long time,int ordinal,List<Sighting> sightings) {
        var neighbours = sightings.stream().map(s -> new Seen(s.id(),Kind.HUNTER,s.position())).toList();
        return Behaviour.demo().decide(new View(97,ordinal,time,new Seen(99,Kind.PREY,EYE),ZERO,neighbours,GRID));
    }

    private static void issue(LocalWorld world,int sequence,long time,Decision d) throws Exception {
        world.command(sequence,time,99,new Decision(d.velocity(),d.duration(),0,0));
        world.runThrough(time);
    }

    @Test void endingContactSurvivesAnObservationSwitchAtItsDeadline() {
        var observer = new Leg(EYE,ZERO,0,200,1,List.of());
        var first = copy(1,1,1,0,new Vec3(259,240,240),new Vec3(-100,0,0));
        var turn = copy(1,1,2,100,first.leg().at(100),new Vec3(100,0,0));
        var hit = Contact.predict(1,observer,first.leg(),0,1,true).orElseThrow();
        assertEquals(150,hit.due());
        var view = new DatedView(GRID,S);
        view.admit(turn);
        view.admit(first);
        var ending = view.ending(hit.due(),EYE,1,Set.of());
        assertEquals(first.leg().at(150),ending.getFirst().position());
        assertTrue(view.observe(hit.due(),EYE,1,Set.of()).isEmpty());
        assertEquals(turn.leg().at(150),view.observe(150,EYE,REACH,Set.of()).getFirst().position());
    }
}
