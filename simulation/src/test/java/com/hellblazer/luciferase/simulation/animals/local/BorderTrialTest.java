// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;

import java.util.*;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import static com.hellblazer.luciferase.simulation.animals.local.BorderTrial.*;
import com.hellblazer.luciferase.common.time.TestClock;

class BorderTrialTest {
    private static final Grid GRID = new Grid(new Vec3(0,0,0),64,2);
    private static final Vec3 START = new Vec3(15,15.99,5);
    private static final Vec3 OUT = new Vec3(20,0,0);
    private static final Vec3 BACK = new Vec3(-20,0,0);
    private static final Leg LEG = new Leg(START,OUT,0,300,1,List.of(9L));
    private static final long A=1, B=2, C=3, ID=17;

    private static BorderTrial<String> domain(long region) {
        return new BorderTrial<>(GRID,new MotionIndex.Region(region,key -> {
            var p = GRID.center(key);
            return p.y()>16 ? C : p.x()>16 ? B : A;
        },1,10,16),new TestClock(0));
    }

    private static BorderTrial<String> source() {
        var a=domain(A);
        a.start(ID,LEG,"payload");
        return a;
    }

    private static List<Sighting> views(BorderTrial<String> a,long time) {
        var history = a.history();
        var last=history.getLast();
        var ghost = new DatedView(GRID,50);
        history.reversed().forEach(ghost::admit);
        assertEquals(PartitionReference.read(history,time,50,START,10,Set.of()),
                     ghost.observe(time,START,10,Set.of()));
        var expected = PartitionReference.read(history,time,0,START,10,Set.of());
        assertEquals(expected,a.local(START,10));
        assertEquals(A,last.owner());
        return ghost.observe(time,START,10,Set.of());
    }

    @Test void turningHomeWithinSlackCancelsDeparture() throws Exception {
        try (var a=domain(A); var b=domain(B)) {
            a.start(ID,new Leg(START,OUT,0,300,0,LEG.frame()),"payload");
            a.turn(75,BACK,100);
            a.through(70);
            views(a,70);
            assertNotEquals(a.state().holding(),a.state().geometric());
            assertTrue(a.image().pending().stream().anyMatch(e -> e.payload().phase()==Phase.MARGIN));
            a.through(75);
            assertTrue(a.image().pending().stream().noneMatch(e -> e.payload().phase()==Phase.MARGIN
                || e.payload().phase()==Phase.CELL && e.payload().version()==0));
            a.through(110);
            views(a,110);
            assertEquals(GRID.key(START),a.state().geometric());
            assertEquals(a.state().geometric(),a.state().holding());
            b.through(110);
            assertTrue(b.trace().isEmpty());
            assertTrue(a.owed().isEmpty());
        }
    }

    @Test void marginHasItsOwnDeadlineInsideOneCell() throws Exception {
        try (var a=source()) {
            a.through(99);
            views(a,99);
            long cell = a.state().geometric();
            assertEquals(cell,GRID.key(LEG.at(100)));
            a.through(100);
            views(a,100);
            assertEquals(100,a.owed().orElseThrow().cut());
            assertEquals(List.of(51L),a.times("cell"));
        }
    }

    @Test void blockedDepartureStopsBeforeOvershoot() throws Exception {
        try (var a=domain(A)) {
            a.open(false);
            a.start(ID,new Leg(START,new Vec3(21,0,0),0,300,1,List.of()),"p");
            a.through(70);
            try (var copy = domain(A)) {
                copy.restore(a.image());
                assertFalse(copy.image().open());
                copy.through(200);
                a.through(200);
                assertEquals(a.state(), copy.state());
                assertEquals(a.trace(), copy.trace());
            }
            views(a,200);
            var state=a.state();
            assertEquals(95,state.leg().end());
            assertTrue(GRID.distance(state.leg().at(200),state.holding())<=1);
            assertEquals(1,a.local(state.leg().at(200),0).size());
            assertTrue(a.owed().isEmpty());
        }
    }

    @Test void reloadRebuildsTheSameHandlesOnce() throws Exception {
        try (var a=source(); var copy=domain(A)) {
            a.turn(80,BACK,100);
            a.work(90,42);
            a.through(70);
            copy.restore(a.image());
            assertEquals(a.state(),copy.state());
            assertEquals(a.image().pending(),copy.image().pending());
            views(copy,70);
            copy.through(125);
            a.through(125);
            assertEquals(a.state(),copy.state());
            assertEquals(a.trace(),copy.trace());
            assertEquals(List.of(90L),copy.times("work 42"));
        }
    }

    @Test void timeoutAndRetryCannotCreateAnExecutor() throws Exception {
        try (var a=source(); var b=domain(B)) {
            a.work(100,40);
            a.work(110,41);
            a.through(100);
            var packet = a.owed().orElseThrow();
            assertEquals(B,packet.to());
            assertEquals(2,packet.number());
            assertEquals("payload",packet.payload());
            assertEquals(List.of(0L,10L),packet.work().stream().map(Work::delay).toList());
            assertFalse(a.hasPendingWork());
            var before = a.trace();
            assertEquals(1,views(a,100).size());
            a.through(149);
            assertEquals(1,views(a,149).size());
            a.through(150);
            assertTrue(views(a,150).isEmpty());
            assertTrue(a.retry().isEmpty());
            a.clock.advance(500);
            assertSame(packet,a.retry().orElseThrow());
            assertTrue(a.retry().isEmpty());
            a.through(300);
            b.through(99);
            assertSame(packet,a.owed().orElseThrow());
            assertEquals(before,a.trace());
            assertTrue(b.trace().isEmpty());
            assertTrue(a.local(START,10).isEmpty());
            assertEquals(LEG.at(100),packet.ending());
            assertEquals(List.of(100L),a.times("finish"));
            assertEquals(List.of(100L),a.times("depart"));
        }
    }

    @Test void destinationAcceptsOnceAndKeepsOriginalDueTimes() throws Exception {
        try (var a=source(); var b=domain(B); var c=domain(C)) {
            a.work(100,40);
            a.work(110,41);
            a.through(100);
            var packet=a.owed().orElseThrow();
            assertFalse(c.accept(packet));
            try (var late = domain(B)) {
                late.through(packet.cut());
                assertFalse(late.accept(packet));
                assertTrue(late.trace().isEmpty());
            }
            b.through(99);
            assertTrue(b.accept(packet));
            assertTrue(b.local(START,10).isEmpty());
            assertTrue(b.trace().isEmpty());
            assertFalse(b.accept(packet));
            b.through(110);
            assertFalse(b.accept(packet));
            assertEquals(List.of(100L),b.times("accept"));
            assertEquals(List.of(100L),b.times("work 40"));
            assertEquals(List.of(110L),b.times("work 41"));
            assertEquals(PartitionReference.read(b.history(),110,0,START,10,Set.of()),b.local(START,10));
            assertEquals(LEG.at(110),b.local(START,10).getFirst().position());
            assertTrue(a.owed().isPresent());
            assertEquals(List.of("accept","work 40","work 41"),b.trace().stream().map(Step::action).toList());
            var history=new ArrayList<>(a.history());
            history.addAll(b.history());
            var view=new DatedView(GRID,50);
            history.reversed().forEach(view::admit);
            for (long t : List.of(149L,150L)) {
                var actual=view.observe(t,START,10,Set.of());
                assertEquals(PartitionReference.read(history,t,50,START,10,Set.of()),actual);
                assertEquals(t<150 ? A : B,actual.getFirst().owner());
            }
        }
    }

    @Test void turnAtNinetyChangesDestinationBeforeOldDeadline() throws Exception {
        try (var a=source(); var b=domain(B); var c=domain(C)) {
            a.turn(90,new Vec3(0,1000,0),5);
            a.through(90);
            views(a,90);
            a.through(101);
            var packet=a.owed().orElseThrow();
            assertEquals(91,packet.cut());
            assertEquals(C,packet.to());
            assertFalse(b.accept(packet));
            assertTrue(c.accept(packet));
            c.through(101);
            views(a,101);
            assertEquals(PartitionReference.read(c.history(),101,0,START,10,Set.of()),c.local(START,10));
            assertEquals(List.of(91L),a.times("depart"));
            assertEquals(List.of(91L),c.times("accept"));
            assertTrue(b.trace().isEmpty());
        }
    }

    @Test void restoredMarginFiresAndReleasesExactlyOnePacket() throws Exception {
        try (var a=source(); var copy=domain(A)) {
            a.through(70);
            copy.restore(a.image());
            assertEquals(a.image().pending(),copy.image().pending());
            a.through(150);
            copy.through(150);
            assertEquals(100,copy.owed().orElseThrow().cut());
            assertEquals(a.owed(),copy.owed());
            assertEquals(a.trace(),copy.trace());
            assertEquals(List.of(100L),copy.times("depart"));
        }
    }

    @Test void newTurnsDoNotReuseTheCarriedOccurrence() throws Exception {
        try (var a=source(); var b=domain(B)) {
            a.turn(150,OUT,20);
            a.through(100);
            assertTrue(b.accept(a.owed().orElseThrow()));
            b.through(101);
            b.turn(120,OUT,30);
            b.turn(130,OUT,30);
            b.through(151);
            assertEquals(List.of(120L,130L,150L),b.times("turn"));
        }
    }

    @Test void sameInstantTurnRunsOnlyAtDestinationAndSecondCrossingWaits() throws Exception {
        try (var a=source(); var b=domain(B)) {
            a.turn(100,BACK,200);
            a.through(250);
            assertTrue(a.times("turn").isEmpty());
            assertTrue(b.accept(a.owed().orElseThrow()));
            b.through(250);
            assertEquals(List.of(100L),b.times("turn"));
            assertEquals(List.of(200L),b.times("wait"));
            assertTrue(b.owed().isEmpty());
            assertEquals(GRID.key(LEG.at(100)),b.state().holding());
            assertEquals(GRID.key(START),b.state().geometric());
            assertEquals(15,b.state().leg().at(250).x());
        }
    }

    @Test void reservedChildStartsAtDestinationWithoutParentFiling() throws Exception {
        try (var a=source(); var b=domain(B)) {
            a.through(70);
            var child=a.reserve(37,120,"child");
            try (var copy = domain(A)) {
                copy.restore(a.image());
                assertEquals(child, copy.image().reservation());
                assertThrows(IllegalStateException.class, () -> copy.reserve(38, 121, "other"));
            }
            a.turn(75,BACK,100);
            a.through(120);
            assertTrue(a.owed().isEmpty());
            assertTrue(b.accept(child));
            assertFalse(b.accept(child));
            b.through(120);
            assertEquals(List.of(120L),b.times("born"));
            assertEquals(37,b.local(START,10).getFirst().id());
            assertEquals(GRID.key(LEG.at(70)),b.state().holding());
            assertEquals(b.state().geometric(),b.state().holding());
            assertNotEquals(a.state().holding(),b.state().holding());
        }
    }
}
