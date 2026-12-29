/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** What a node holds, sends and takes up of regions that change hands. A hosts R1 and R2; every node has the same maps. */
class RegionStatesTest {

    private static final long RUN = 1;
    private static final UUID R1 = new UUID(0, 1), R2 = new UUID(0, 2);

    private final OwnershipMaps maps = new OwnershipMaps();
    private final RegionStates  a    = new RegionStates(A);
    private final RegionStates  b    = new RegionStates(B);
    private final RegionStates  c    = new RegionStates(C);
    /** The states of single entities, of A, B and C. */
    private final List<HandoverStates>     states   = List.of(new HandoverStates(A), new HandoverStates(B),
                                                              new HandoverStates(C));
    /** What is in a region's cells, besides one entity that never moved. */
    private final Map<UUID, RegionState.Resident> visitors = new HashMap<>();
    private long height;
    private long sequence;

    @BeforeEach
    void open() {
        var seed = List.of(new PlacementEntry(R1, cell(1), A), new PlacementEntry(R2, cell(2), A));
        for (var node : List.of(A, B, C)) {
            open(node, RUN, node.equals(A) ? seed : List.of());
        }
    }

    private void open(Digest node, long run, List<PlacementEntry> seed) {
        apply(new Batch(Batch.FORMAT, new BatchId(node, run, 0), false, seed, null, 0, List.of(), List.of(), 0));
    }

    private void apply(Batch batch) {
        var result = maps.apply(batch, ++height);
        assertEquals(List.of(), result.regionsSkipped());
        assertEquals(List.of(), result.skipped());
        var nodes = List.of(a, b, c);
        for (int i = 0; i < nodes.size(); i++) {
            nodes.get(i).applied(result, maps, RUN, this::inside, states.get(i));
            states.get(i).applied(batch.id(), result, Outbox.start(RUN), id -> TestNode.state(1));
        }
    }

    private List<RegionState.Resident> inside(UUID region) {
        var inside = new ArrayList<>(List.of(resident("in" + region.getLeastSignificantBits(), 0)));
        if (visitors.containsKey(region)) {
            inside.add(visitors.get(region));
        }
        return inside;
    }

    /** A moves an entity from R2 to R1. */
    private void visit(String id) {
        apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, ++sequence), false, List.of(), null, 0,
                        List.of(new Move(id, 0, R2, 1, R1, TestNode.state(1))), List.of(), 0));
    }

    private void say(Digest node, long run, RegionItems items) {
        apply(new Batch(Batch.FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, 0, List.of(),
                        List.of(), List.of(), List.of(), List.of(), items, 0));
    }

    private void give(Digest node, Digest target, UUID region, long epoch) {
        say(node, RUN, new RegionItems(null, List.of(),
                                       new RegionMove(target, List.of(new RegionMove.Given(region, epoch)), List.of()),
                                       List.of()));
    }

    private void evictA() {
        long beats = maps.ownership().node(A).orElseThrow().beats();
        for (var by : List.of(B, C)) {
            apply(new Batch(Batch.FORMAT, new BatchId(by, RUN, ++sequence), false, List.of(), null, 0, List.of(),
                            List.of(), List.of(), List.of(), List.of(new Silent(A, RUN, beats)), 0));
        }
    }

    private void take(BackupName backup, Takeover.Taken... regions) {
        say(B, RUN, new RegionItems(null, List.of(), null,
                                    List.of(new Takeover(A, RUN, backup, List.of(regions), List.of(), List.of()))));
    }

    private static RegionState.Resident resident(String id, long version) {
        return new RegionState.Resident(id, version, TestNode.state(1), false);
    }

    private static Set<String> ids(List<RegionState> states) {
        return states.stream().flatMap(s -> s.entities().stream()).map(e -> e.entityId()).collect(Collectors.toSet());
    }

    private boolean runs(RegionStates node, UUID region) {
        return node.has(region, maps.placement().hosting(region).orElseThrow());
    }

    @Test
    void aRegionRunsAtItsNewHostOnceItsStateIsThere() {
        give(A, B, R1, 1);
        assertFalse(runs(b, R1));
        assertEquals(List.of(), b.takeUp(maps, RUN));
        var send = a.toSend(maps).getFirst();
        assertEquals(B, send.target());
        assertFalse(b.receive(C, RUN, send.state(), maps), "C does not owe it");
        assertFalse(b.receive(A, RUN + 1, new RegionState(R1, 1, List.of()), maps), "nor does another run of A");
        assertTrue(b.receive(A, RUN, send.state(), maps));
        assertEquals(Set.of("in1"), ids(b.takeUp(maps, RUN)));
        assertTrue(runs(b, R1));
        assertEquals(List.of(), b.takeUp(maps, RUN), "once");

        assertEquals(List.of(new RegionArrival(R1, 2)), b.arrived(maps, RUN));
        assertFalse(a.held().isEmpty(), "A holds it until the arrival is in the log");
        say(B, RUN, new RegionItems(null, b.arrived(maps, RUN), null, List.of()));
        assertTrue(runs(b, R1));
        assertEquals(List.of(), b.arrived(maps, RUN));
        assertTrue(a.held().isEmpty());
    }

    @Test
    void aStateThatComesBeforeTheMoveIsKept() {
        assertTrue(b.receive(A, RUN, new RegionState(R1, 1, List.of(resident("early", 0))), maps));
        assertEquals(List.of(), b.takeUp(maps, RUN));
        give(A, B, R1, 1);
        assertEquals(Set.of("early"), ids(b.takeUp(maps, RUN)));
    }

    @Test
    void aHostThatHasNotTheStateYetCannotSendIt() {
        give(A, B, R1, 1);
        evictA();
        take(null, new Takeover.Taken(R2, C, false));
        assertEquals(1, b.takeUp(maps, RUN).size(), "no backup was found: B goes on from the maps");
        assertEquals(Set.of(), ids(b.takeUp(maps, RUN)));
        assertTrue(runs(b, R1));
    }

    @Test
    void allNewHostsStartFromTheBackupNamed() {
        var name = new BackupName(4, 2);
        evictA();
        take(name, new Takeover.Taken(R1, B, true), new Takeover.Taken(R2, C, true));
        assertEquals(1, b.missing(maps, RUN).size());
        assertEquals(name, b.missing(maps, RUN).getFirst().backup());
        b.receive(new Backup(A, RUN, new BackupName(5, 2), List.of(), List.of(), List.of()));
        assertEquals(List.of(), b.takeUp(maps, RUN), "that is another backup of the run");
        var backup = new Backup(A, RUN, name, List.of(new RegionState(R1, 1, List.of(resident("x", 0))),
                                                      new RegionState(R2, 1, List.of(resident("y", 0)))), List.of(),
                                List.of());
        b.receive(backup);
        c.receive(backup);
        assertEquals(Set.of("x"), ids(b.takeUp(maps, RUN)));
        assertEquals(Set.of("y"), ids(c.takeUp(maps, RUN)));
        assertEquals(List.of(), b.missing(maps, RUN));
        assertTrue(runs(b, R1) && runs(c, R2));
    }

    @Test
    void aStateThatADeadNodeStillHadToSendComesFromItsBackup() {
        give(A, B, R1, 1);
        evictA();
        var name = new BackupName(4, height);
        take(name, new Takeover.Taken(R2, C, true));
        assertFalse(b.receive(A, RUN, new RegionState(R1, 1, List.of(resident("late", 0))), maps),
                    "its run is closed: all start from the backup");
        b.receive(new Backup(A, RUN, name, List.of(), List.of(new RegionState(R1, 1, List.of(resident("x", 0)))),
                             List.of()));
        assertEquals(Set.of("x"), ids(b.takeUp(maps, RUN)));
    }

    @Test
    void onlyWhatTheMapsPutThereIsTakenUp() {
        // "moved" goes to C's region first, and "gone" is removed after it moved.
        give(A, C, R2, 1);
        apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, ++sequence), false, List.of(), null, 0,
                        List.of(new Move("moved", 0, R1, 1, R2, TestNode.state(1)),
                                new Move("gone", 0, R1, 1, R1, TestNode.state(1)),
                                new Move("same", 0, R1, 1, R1, TestNode.state(1))), List.of(), 0));
        apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, ++sequence), false, List.of(), null, 0, List.of(),
                        List.of(new Removal("gone", 1, R1, 1)), 0));
        give(A, B, R1, 1);
        b.receive(A, RUN, new RegionState(R1, 1, List.of(resident("moved", 0), resident("gone", 1), resident("same", 1),
                                                         resident("still", 0), resident("dropped", 3),
                                                         new RegionState.Resident("leaving", 0, TestNode.state(1),
                                                                                  true))), maps);
        assertEquals(Set.of("same", "still"), ids(b.takeUp(maps, RUN)));
    }

    @Test
    void aRegionThatComesBackToItsSourceBeforeItWasSentStartsFromWhatTheSourceHolds() {
        give(A, B, R1, 1);
        // B restarts without having had the state, and its old run's regions go to A.
        open(B, RUN + 1, List.of());
        say(C, RUN, new RegionItems(null, List.of(), null,
                                    List.of(new Takeover(B, RUN, null, List.of(new Takeover.Taken(R1, A, false)),
                                                         List.of(), List.of()))));
        assertFalse(runs(a, R1));
        assertEquals(List.of(), a.toSend(maps));
        assertEquals(Set.of("in1"), ids(a.takeUp(maps, RUN)));
        assertTrue(runs(a, R1));
    }

    /** The host had the entity's state and ran it on, and gave the region away before its arrival was in the log. */
    @Test
    void whatTheLastHostHadCountsOverTheStateThatTheMapsStillAwait() {
        give(A, B, R1, 1);
        assertTrue(b.receive(A, RUN, a.toSend(maps).getFirst().state(), maps));
        b.takeUp(maps, RUN);
        say(B, RUN, new RegionItems(null, b.arrived(maps, RUN), null, List.of()));
        visit("bird");
        var old = new HandoverState("bird", 1, TestNode.state(1));
        assertTrue(states.get(1).receive(A, old, maps));
        assertEquals(1, states.get(1).takeUp(maps).size());
        visitors.put(R1, new RegionState.Resident("bird", 1, TestNode.state(7), false));
        give(B, C, R1, 2);

        assertTrue(maps.ownership().awaited("bird").isPresent());
        assertTrue(c.receive(B, RUN, b.toSend(maps).getFirst().state(), maps));
        var region = c.takeUp(maps, RUN).getFirst();
        assertEquals(Set.of("in1", "bird"), ids(List.of(region)));
        states.get(2).came(region, maps);
        assertTrue(states.get(2).arrived("bird", maps.ownership().awaited("bird").orElseThrow()));
        states.get(2).receive(A, old, maps);
        assertEquals(List.of(), states.get(2).takeUp(maps), "A's state is older than what C runs");
    }

    @Test
    void aSnapshotOfAnEntityWhoseStateHasNotComeStaysOutOfTheRegionsState() {
        give(A, B, R1, 1);
        assertTrue(b.receive(A, RUN, a.toSend(maps).getFirst().state(), maps));
        b.takeUp(maps, RUN);
        say(B, RUN, new RegionItems(null, b.arrived(maps, RUN), null, List.of()));
        visit("bird");
        visitors.put(R1, resident("bird", 1));
        assertEquals(Set.of("in1"), ids(b.backup(1, maps, RUN, this::inside, states.get(1)).regions()));
        give(B, C, R1, 2);
        assertEquals(Set.of("in1"), ids(b.held()));

        assertTrue(c.receive(B, RUN, b.toSend(maps).getFirst().state(), maps));
        states.get(2).came(c.takeUp(maps, RUN).getFirst(), maps);
        assertTrue(states.get(2).receive(A, new HandoverState("bird", 1, TestNode.state(1)), maps));
        assertEquals(1, states.get(2).takeUp(maps).size(), "C waits for A's state");
    }

    /** The node builds its stores anew when it gets a region again, so what it took up the first time does not count. */
    @Test
    void aStateTakenUpBeforeTheRegionWentAndCameBackIsTakenUpAgain() {
        give(A, B, R1, 1);
        assertTrue(b.receive(A, RUN, a.toSend(maps).getFirst().state(), maps));
        b.takeUp(maps, RUN);
        say(B, RUN, new RegionItems(null, b.arrived(maps, RUN), null, List.of()));
        visit("bird");
        var state = new HandoverState("bird", 1, TestNode.state(1));
        assertTrue(states.get(1).receive(A, state, maps));
        assertEquals(List.of(state), states.get(1).takeUp(maps));
        give(B, C, R1, 2);
        assertEquals(List.of(), states.get(1).takeUp(maps));
        assertTrue(c.receive(B, RUN, b.toSend(maps).getFirst().state(), maps));
        c.takeUp(maps, RUN);
        say(C, RUN, new RegionItems(null, c.arrived(maps, RUN), null, List.of()));
        give(C, B, R1, 3);
        assertEquals(List.of(state), states.get(1).takeUp(maps));
    }

    @Test
    void whenTheRunIsOverNothingIsLeft() {
        give(A, B, R1, 1);
        assertFalse(a.held().isEmpty());
        assertFalse(a.copy().held().isEmpty());
        evictA();
        assertTrue(a.held().isEmpty());
        assertEquals(List.of(), a.takeUp(maps, RUN));
    }
}
