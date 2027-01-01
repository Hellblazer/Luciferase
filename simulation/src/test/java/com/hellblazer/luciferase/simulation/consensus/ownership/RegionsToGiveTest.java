/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** When A gives a region away: R1 and R2 are its own, R3 is B's. */
class RegionsToGiveTest {

    private static final long        RUN  = 1;
    private static final long        TICK = 10;
    private static final UUID        R1   = new UUID(0, 1), R2 = new UUID(0, 2), R3 = new UUID(0, 3);
    private static final Set<Digest> VIEW = Set.of(A, B, C);
    /** A backup from after the request, with the regions at the epochs that they have. */
    private static final SubmitRule.Confirmed SAFE = confirmed(TICK + 1, Map.of(R1, 1L, R2, 1L));

    private final OwnershipMaps              maps    = new OwnershipMaps();
    private final RegionStates               regions = new RegionStates(A);
    private final RegionsToGive              toGive  = new RegionsToGive(A);
    private final Map<String, TetreeKey<?>>  cells   = new HashMap<>();
    private       Outbox                     outbox  = Outbox.start(RUN);
    private       long                       height;
    private       long                       sequence;

    private static SubmitRule.Confirmed confirmed(long tick, Map<UUID, Long> regions) {
        return new SubmitRule.Confirmed(new BackupName(tick, 1), regions);
    }

    @BeforeEach
    void open() {
        var seed = List.of(new PlacementEntry(R1, cell(1), A), new PlacementEntry(R2, cell(2), A),
                           new PlacementEntry(R3, cell(3), B));
        for (var node : List.of(A, B, C)) {
            apply(new Batch(Batch.FORMAT, new BatchId(node, RUN, 0), false, node.equals(A) ? seed : List.of(), null, 0,
                            List.of(), List.of(), 0));
        }
    }

    private void apply(Batch batch) {
        var result = maps.apply(batch, ++height);
        assertEquals(List.of(), result.skipped());
        assertEquals(List.of(), result.regionsSkipped());
        regions.applied(result, maps, RUN, r -> List.of(), new HandoverStates(A));
    }

    private Batch moving(Move move) {
        return new Batch(Batch.FORMAT, new BatchId(A, RUN, ++sequence), false, List.of(), null, 0, List.of(move),
                         List.of(), 0);
    }

    private Batch giving(RegionMove move) {
        return new Batch(Batch.FORMAT, new BatchId(A, RUN, ++sequence), false, List.of(), null, 0, List.of(), List.of(),
                         List.of(), List.of(), List.of(), new RegionItems(null, List.of(), move, List.of()), 0);
    }

    private static Move move(String id, long version, UUID from, UUID to) {
        return new Move(id, version, from, 1, to, TestNode.state(1));
    }

    private void undecided(Batch... batches) {
        outbox = new Outbox(RUN, sequence + 1, 0, List.of(batches), List.of());
    }

    private boolean ask(UUID region, Digest target) {
        return toGive.ask(region, 1, target, maps, RUN, TICK, VIEW);
    }

    private RegionsToGive.Now next(SubmitRule.Confirmed confirmed) {
        return toGive.next(maps, outbox, regions, cells, confirmed, VIEW);
    }

    private static RegionMove to(Digest target, UUID... regions) {
        return new RegionMove(target, Arrays.stream(regions).map(r -> new RegionMove.Given(r, 1)).toList(),
                              List.of());
    }

    @Test
    void aRegionGoesOnceABackupFromAfterTheRequestIsConfirmed() {
        assertTrue(ask(R1, B));
        for (var early : List.of(SubmitRule.Confirmed.NOTHING, confirmed(TICK, Map.of(R1, 1L)),
                                 confirmed(TICK + 1, Map.of(R2, 1L)))) {
            assertEquals(new RegionsToGive.Now(Set.of(R1), null), next(early), early::toString);
            assertFalse(toGive.isLeaving(R1));
        }
        assertEquals(new RegionsToGive.Now(Set.of(R1), to(B, R1)), next(SAFE));
        assertTrue(toGive.isLeaving(R1));
        assertFalse(toGive.isLeaving(R2));
    }

    @Test
    void theBorderIsClosedFromTheRequestOn() {
        assertTrue(toGive.isFree(R1, R2));
        ask(R1, B);
        assertFalse(toGive.isFree(R1, R2));
        assertFalse(toGive.isFree(R2, R1));
        assertTrue(toGive.isFree(R1, R1), "it is no crossing");
        toGive.clear();
        assertTrue(toGive.isFree(R1, R2));
        assertEquals(RegionsToGive.Now.NOTHING, next(SAFE));
    }

    @Test
    void onlyItsOwnRegionsAtTheirEpochGoAndOnlyToAnotherThatIsUp() {
        assertFalse(ask(R3, C), "B's");
        assertFalse(ask(R1, A), "to itself");
        assertFalse(ask(R1, P), "it has not begun");
        assertFalse(toGive.ask(R1, 2, B, maps, RUN, TICK, VIEW), "another epoch");
        assertFalse(toGive.ask(R1, 1, B, maps, RUN + 1, TICK, VIEW), "another run");
        assertFalse(toGive.ask(R1, 1, B, maps, RUN, TICK, Set.of(A, C)), "not in the view");
        assertEquals(Set.of(), toGive.closed());
        assertTrue(ask(R1, B));
        assertTrue(ask(R1, B), "asked again");
        assertFalse(ask(R1, C), "it goes to B");
    }

    /**
     * A direct world's log refuses a move of a region, so a node is asked for none: its border would close and stay
     * closed.
     */
    @Test
    void noRegionIsGivenInADirectWorld() {
        var direct = new DirectHarness(3, 1);
        var source = direct.node(0);
        var target = direct.node(1).self();
        var view = Set.of(source.self(), target, direct.node(2).self());
        var region = DirectHarness.region(0);
        var given = new RegionsToGive(source.self());
        long epoch = source.maps().placement().hosting(region).orElseThrow().epoch();
        assertTrue(Takeovers.receivers(source.maps(), view).contains(target), "the target could have it");

        assertFalse(given.ask(region, epoch, target, source.maps(), source.run(), TICK, view));
        assertEquals(Set.of(), given.closed(), "the border stays open");
    }

    @Test
    void regionsForOneNodeGoTogetherAndThoseForAnotherAfterThem() {
        ask(R1, B);
        ask(R2, B);
        assertEquals(to(B, R1, R2), next(SAFE).move());
        toGive.clear();
        ask(R1, B);
        ask(R2, C);
        var first = giving(next(SAFE).move());
        assertEquals(to(B, R1), first.regions().move());
        undecided(first);
        assertNull(next(SAFE).move(), "one is undecided");
        apply(first);
        assertEquals(new RegionsToGive.Now(Set.of(R2), to(C, R2)), next(SAFE));
    }

    @Test
    void aRegionWaitsForAnUndecidedMoveOfAnEntityInIt() {
        cells.put("e", cell(1));
        ask(R1, B);
        ask(R2, B);
        var move = moving(move("e", 0, R1, R3));
        undecided(move);
        assertEquals(to(B, R2), next(SAFE).move(), "nothing keeps the other");
        apply(move);
        cells.remove("e");
        assertEquals(to(B, R1, R2), next(SAFE).move());
    }

    @Test
    void anEntityThatIsElsewhereThanTheMapSaysIsCorrected() {
        apply(moving(move("e", 0, R1, R2)));
        cells.put("e", cell(1)); // it is back in R1, without the log
        for (var asked : List.of(R1, R2)) {
            toGive.clear();
            ask(asked, B);
            assertEquals(List.of(new Correction("e", 1, R1)), next(SAFE).move().corrections(), asked::toString);
        }
        cells.put("e", cell(2));
        assertEquals(List.of(), next(SAFE).move().corrections());
    }

    @Test
    void aRequestEndsWhenTheReceiverIsGoneUnlessTheLogMayStillDecideIt() {
        ask(R1, B);
        var move = giving(next(SAFE).move());
        undecided(move);
        assertEquals(Set.of(R1), toGive.next(maps, outbox, regions, cells, SAFE, Set.of(A, C)).closed());
        assertTrue(toGive.isLeaving(R1));
        undecided();
        assertEquals(RegionsToGive.Now.NOTHING, toGive.next(maps, outbox, regions, cells, SAFE, Set.of(A, C)));
        assertTrue(toGive.isFree(R1, R2));
        assertFalse(toGive.isLeaving(R1));
    }

    /** Without backups there is nothing to wait for. */
    @Test
    void aNodeWithoutBackupsGivesAtOnce() {
        ask(R1, B);
        assertEquals(to(B, R1), next(null).move());
    }
}
