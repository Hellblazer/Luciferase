/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** Who takes over what of a run that is closed, and what the takeover says. P is a padding member. */
class TakeoversTest {

    private static final long RUN = 1;

    private final OwnershipMaps maps = new OwnershipMaps();
    private long height;
    private long sequence;

    /** The regions 1 to n, in the order of the curve: {@code hosts} gives each its node. */
    private void open(Digest... hosts) {
        var seed = IntStream.range(0, hosts.length)
                            .mapToObj(i -> new PlacementEntry(region(i + 1), at(i), hosts[i]))
                            .toList();
        for (var node : List.of(A, B, C, P)) {
            apply(new Batch(Batch.FORMAT, new BatchId(node, RUN, 0), node.equals(P), node.equals(A) ? seed : List.of(),
                            null, 0, List.of(), List.of(), 0));
        }
    }

    /** Cells of level 2 that follow one another on the curve. */
    private static TetreeKey<?> at(int i) {
        return TetreeKey.create((byte) 2, i, 0);
    }

    private static UUID region(int i) {
        return new UUID(0, i);
    }

    private ApplyResult apply(Batch batch) {
        return maps.apply(batch, ++height);
    }

    private ApplyResult say(Digest node, long run, RegionItems items) {
        return apply(new Batch(Batch.FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, 0, List.of(),
                               List.of(), List.of(), List.of(), List.of(), items, 0));
    }

    private void move(String id, long version, Digest node, UUID from, UUID to) {
        var move = new Move(id, version, from, maps.placement().hosting(from).orElseThrow().epoch(), to,
                            TestNode.state(1));
        assertEquals(1, apply(new Batch(Batch.FORMAT, new BatchId(node, RUN, ++sequence), false, List.of(), null, 0,
                                        List.of(move), List.of(), 0)).moved().size());
    }

    /** The first of {@code by} silences the node, and the second evicts it. */
    private void evict(Digest node, Digest... by) {
        long beats = maps.ownership().node(node).orElseThrow().beats();
        for (var one : by) {
            apply(new Batch(Batch.FORMAT, new BatchId(one, RUN, ++sequence), false, List.of(), null, 0, List.of(),
                            List.of(), List.of(), List.of(), List.of(new Silent(node, RUN, beats)), 0));
        }
        assertTrue(maps.ownership().isEvicted(node));
    }

    private void take(Digest leader, Takeovers.Due due, Backup backup, Digest... targets) {
        var result = say(leader, RUN, new RegionItems(null, List.of(), null,
                                                      List.of(Takeovers.of(due, maps, backup, List.of(targets)))));
        assertEquals(List.of(), result.regionsSkipped());
    }

    private static Takeovers.Due due(Digest node) {
        return new Takeovers.Due(node, RUN);
    }

    private static RegionState holding(int region, long epoch, RegionState.Resident... entities) {
        return new RegionState(region(region), epoch, List.of(entities));
    }

    private static RegionState.Resident resident(String id, long version) {
        return new RegionState.Resident(id, version, TestNode.state(5), false);
    }

    private Backup backup(long tick, List<RegionState> regions, HandoverState... owed) {
        return new Backup(A, RUN, new BackupName(tick, height), regions, List.of(), List.of(owed));
    }

    private List<Takeovers.Due> dueBy(Digest node) {
        return Takeovers.due(node, maps);
    }

    @Test
    void theNodeWhoseEntryEvictedItTakesItOver() {
        open(A, A, B, C);
        for (var node : List.of(A, B, C, P)) {
            assertEquals(List.of(), dueBy(node));
        }
        evict(A, B, C);
        assertEquals(List.of(due(A)), dueBy(C));
        assertEquals(List.of(), dueBy(B));
        take(C, due(A), null, B, C);
        assertEquals(List.of(), dueBy(C));
    }

    /** The one that was to lead dies too: whoever takes over from it takes over both. */
    @Test
    void theLeadGoesOnWithTheLeadersOwnTakeover() {
        open(A, B, C);
        evict(A, B, C);
        apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, ++sequence), false, List.of(), null, 0, List.of(), List.of(),
                        List.of(), List.of(), List.of(new Silent(C, RUN, 1, true)), 0));
        assertTrue(maps.ownership().isEvicted(C));
        assertEquals(Set.of(due(A), due(C)), new HashSet<>(dueBy(B)));
        assertEquals(List.of(B), Takeovers.receivers(maps, null));
    }

    @Test
    void aNodeThatIsBackTakesOverItsEarlierRuns() {
        open(A, A, B, C);
        apply(new Batch(Batch.FORMAT, new BatchId(A, RUN + 1, 0), false, List.of(), null, 0, List.of(), List.of(), 0));
        assertEquals(List.of(due(A)), dueBy(A));
        assertEquals(List.of(), dueBy(B));
        assertEquals(List.of(), dueBy(C));
    }

    /** It hosts nothing, and an entity still waits for a state from it. */
    @Test
    void aRunThatOnlyOwesAStateIsDueToo() {
        open(A, B, C);
        move("x", 0, A, region(1), region(2));
        var move = new RegionMove(B, List.of(new RegionMove.Given(region(1), 1)), List.of());
        assertEquals(1, say(A, RUN, new RegionItems(null, List.of(), move, List.of())).regions().size());
        evict(A, B, C);
        assertEquals(List.of(due(A)), dueBy(C));
        var takeover = Takeovers.of(due(A), maps, backup(3, List.of(), new HandoverState("x", 1, TestNode.state(5))),
                                    List.of(B, C));
        assertEquals(List.of(), takeover.regions());
        assertEquals(List.of(new Takeover.Owed("x", 1, TestNode.state(5))), takeover.states());
    }

    @Test
    void onlyMembersOfTheViewWithAnOpenRunGetRegions() {
        open(A, B, C);
        assertEquals(Set.of(A, B, C), Set.copyOf(Takeovers.receivers(maps, null)), "no padding member");
        assertEquals(List.of(B), Takeovers.receivers(maps, Set.of(B, P)));
        evict(A, B, C);
        assertEquals(Set.of(B, C), Set.copyOf(Takeovers.receivers(maps, Set.of(A, B, C, P))));
    }

    /** Each gets one piece of the stretch, and afterwards they host as nearly the same as they can. */
    @Test
    void theSurvivorsShareTheStretchInOnePieceEach() {
        open(A, A, A, A, A, A, B, C, C, C);
        var lost = IntStream.rangeClosed(1, 6).mapToObj(TakeoversTest::region).toList();
        var shares = Takeovers.share(lost, maps, List.of(B, C));
        var order = new ArrayList<Digest>();
        for (var region : lost) {
            if (order.isEmpty() || !order.getLast().equals(shares.get(region))) {
                order.add(shares.get(region));
            }
        }
        assertEquals(2, order.size(), () -> "in one piece each: " + shares);
        var count = shares.values().stream().collect(Collectors.groupingBy(n -> n, Collectors.counting()));
        assertEquals(new HashMap<>(Map.of(B, 4L, C, 2L)), new HashMap<>(count), "five regions each");
        assertEquals(shares, Takeovers.share(lost.reversed(), maps, List.of(C, B)), "whatever the order");
        assertThrows(IllegalArgumentException.class, () -> Takeovers.share(lost, maps, List.of()));
    }

    /** There are more nodes than regions. */
    @Test
    void whoHostsLeastGetsTheOnlyRegion() {
        open(A, B, B, C);
        assertEquals(Map.of(region(1), C), Takeovers.share(List.of(region(1)), maps, List.of(B, C)));
    }

    /** A cell of a coarser level begins where its first child does. */
    @Test
    void cellsOfSeveralLevelsAreInTheOrderOfTheCurve() {
        var coarse = TetreeKey.create((byte) 1, 1, 0);
        assertTrue(Takeovers.onCurve(at(63)).compareTo(Takeovers.onCurve(coarse)) < 0);
        assertEquals(0, Takeovers.onCurve(at(64)).compareTo(Takeovers.onCurve(coarse)));
        assertTrue(Takeovers.onCurve(at(65)).compareTo(Takeovers.onCurve(coarse)) > 0);
    }

    @Test
    void theTakeoverSaysWhichRegionsAreInTheBackup() {
        open(A, A, B, C);
        var backup = backup(3, List.of(holding(1, 1), holding(2, 7), holding(3, 1)));
        evict(A, B, C);
        var takeover = Takeovers.of(due(A), maps, backup, List.of(B, C));
        assertEquals(backup.name(), takeover.backup());
        assertEquals(Map.of(region(1), true, region(2), false),
                     takeover.regions().stream().collect(Collectors.toMap(t -> t.region(), t -> t.arrived())),
                     "region 2 is in it at another epoch, and region 3 was never A's");
        assertThrows(IllegalArgumentException.class,
                     () -> Takeovers.of(new Takeovers.Due(B, RUN), maps, backup, List.of(C)), "a backup of A");
    }

    @Test
    void aBackupOlderThanTheLastConfirmedCountsAsNone() {
        open(A, B, C);
        var old = backup(3, List.of(holding(1, 1)));
        say(A, RUN, new RegionItems(new BackupName(4, height), List.of(), null, List.of()));
        evict(A, B, C);
        assertNull(Takeovers.of(due(A), maps, old, List.of(B)).backup());
        assertNotNull(Takeovers.of(due(A), maps, backup(4, List.of(holding(1, 1))), List.of(B)).backup());
    }

    /** An entity crosses between the regions of one node without the log, so the maps may have it in the other. */
    @Test
    void anEntityGoesWithTheRegionInWhoseBackupItIs() {
        open(A, A, B, C);
        move("crossed", 0, A, region(1), region(2));
        move("stayed", 0, A, region(1), region(2));
        move("left", 0, A, region(1), region(3));
        var backup = backup(3, List.of(holding(1, 1, resident("crossed", 1), resident("left", 0)),
                                       holding(2, 1, resident("stayed", 1), resident("new", 0))));
        evict(A, B, C);
        assertEquals(List.of(new Correction("crossed", 1, region(1))),
                     Takeovers.of(due(A), maps, backup, List.of(B, C)).corrections());
    }

    @Test
    void theStatesThatItOwedComeFromTheBackup() {
        open(A, B, C);
        for (var id : List.of("owed", "older", "removed", "unknown")) {
            move(id, 0, A, region(1), region(2));
        }
        var backup = backup(3, List.of(holding(1, 1)), new HandoverState("owed", 1, TestNode.state(5)),
                            new HandoverState("older", 7, TestNode.state(5)), new HandoverState("removed", 1, null));
        evict(A, B, C);
        var takeover = Takeovers.of(due(A), maps, backup, List.of(B, C));
        assertEquals(List.of(new Takeover.Owed("owed", 1, TestNode.state(5))), takeover.states());
        take(C, due(A), backup, B, C);
        assertEquals(TestNode.state(5), maps.ownership().owned("owed").orElseThrow().state());
        assertEquals(TestNode.state(1), maps.ownership().owned("unknown").orElseThrow().state());
        assertEquals(Set.of(), Set.copyOf(maps.ownership().waiting()));
    }
}
