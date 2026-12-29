/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.List;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-025, "Test Plan": the scenarios of a handover, from the decision on a move to the end of the wait. Running an
 * entity changes it here ({@link World#ageing}), so that each tick also checks that the entity goes on from where it
 * stopped, or from a snapshot where a node lost it. State messages arrive when the test hands them over.
 */
@Timeout(60)
class HandoverScenarioTest {

    private World  world;
    private String entity;

    @BeforeEach
    void open() {
        world = World.open();
        world.ageing = true;
        world.holdMail = true;
        entity = world.a().create(cell(1));
    }

    private static double age(TestNode node, String entityId) {
        return node.store.get(entityId).state().position().y;
    }

    private void tick(int ticks) {
        for (int i = 0; i < ticks; i++) {
            world.tickAll();
        }
    }

    /** A's move of the entity to B is decided, after A has run the entity on for some ticks; nobody has applied it. */
    private void decideTheMove() {
        tick(3);
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        world.a().crossing.clear();
        tick(4);
        assertEquals(List.of(world.a()), world.runners(entity), "it runs on while its move is undecided");
        world.decide(move);
    }

    private World.Mail onlyLetter() {
        assertEquals(1, world.mail.size(), () -> world.mail.toString());
        return world.mail.getFirst();
    }

    private static void assertOwes(Digest from, long version, OwnershipMap.Wait wait, String... why) {
        assertNotNull(wait, () -> String.join("", why));
        assertEquals(from, wait.from(), () -> String.join("", why));
        assertEquals(version, wait.version(), () -> String.join("", why));
    }

    private OwnershipMap.Wait awaited(TestNode node) {
        return node.maps.ownership().awaited(entity).orElse(null);
    }

    @Test
    void theTargetGoesOnFromTheStateInWhichTheSourceStoppedAndNotFromTheSnapshot() {
        decideTheMove();
        world.catchUp(world.b());
        tick(5);
        assertEquals(List.of(world.a()), world.runners(entity), "the source has not applied the move");
        var snapshot = world.b().maps.ownership().owned(entity).orElseThrow().state().position().y;
        var last = age(world.a(), entity);
        assertTrue(last >= snapshot + 9, "the state is " + (last - snapshot) + " ticks newer than the snapshot");

        world.catchUp(world.a());
        assertEquals(List.of(), world.runners(entity), "its state is on the way");
        assertEquals(last, onlyLetter().message().state().position().y);
        world.hand(onlyLetter());
        assertEquals(List.of(world.b()), world.runners(entity));
        assertEquals(last, age(world.b(), entity));
        world.settle();
        assertNull(awaited(world.c()));
        assertEquals(0, world.a().states.held(), "nobody waits for it any more");
        assertEquals(0, world.wentBack);
    }

    @Test
    void aStateMessageThatIsLostIsSentAgainAndARepeatedOneSetsNothingBack() {
        decideTheMove();
        world.deliverAll();
        var letter = onlyLetter();
        world.mail.clear();
        tick(3);
        assertEquals(List.of(), world.runners(entity));
        assertEquals(letter, onlyLetter(), "sent again, the same");

        assertTrue(world.hand(letter));
        tick(3);
        var age = age(world.b(), entity);
        world.hand(letter);
        assertEquals(age, age(world.b(), entity), "while the arrival is undecided");
        tick(1);
        world.settle();
        age = age(world.b(), entity);
        assertFalse(world.hand(letter), "after it");
        assertEquals(age, age(world.b(), entity));

        // The entity goes on to C, and a late copy finds a wait for another state.
        world.b().cross(entity, BUBBLE_C);
        world.settle();
        assertEquals(List.of(world.c()), world.runners(entity));
        assertFalse(world.hand(letter));
        assertFalse(world.c().receive(A, letter.message()));
        tick(2);
        assertEquals(0, world.wentBack);
    }

    @Test
    void aStateFromANodeThatDoesNotOweItOrForAnotherMoveIsNotTaken() {
        decideTheMove();
        world.deliverAll();
        var message = onlyLetter().message();
        var forged = new HandoverState(entity, 1, TestNode.state(99));
        assertFalse(world.b().receive(C, forged), "C owes nothing");
        assertFalse(world.b().receive(B, forged), "nor does B itself");
        assertFalse(world.b().receive(C, new HandoverState(entity, 1, null)), "nor may C remove it");
        assertEquals(List.of(), world.runners(entity));
        world.hand(onlyLetter());
        assertEquals(message.state().position().x, world.b().store.get(entity).state().position().x);
    }

    @Test
    void aStateThatComesBeforeTheReceiverHasAppliedTheMoveWaitsForIt() {
        for (boolean forgedToo : new boolean[] { false, true }) {
            open();
            decideTheMove();
            world.catchUp(world.a());
            if (forgedToo) {
                // Who owes the state is not known here yet, so both are kept, and the map then tells them apart.
                world.b().receive(C, new HandoverState(entity, 1, TestNode.state(99)));
            }
            var last = onlyLetter().message().state();
            assertTrue(world.hand(onlyLetter()));
            if (forgedToo) {
                world.b().receive(C, new HandoverState(entity, 1, null));
            }
            tick(3);
            assertEquals(List.of(), world.runners(entity));
            world.catchUp(world.b());
            assertEquals(List.of(world.b()), world.runners(entity), "it has everything it needs");
            assertEquals(last, world.b().store.get(entity).state());
            world.settle();
            assertEquals(0, world.wentBack);
        }
    }

    @Test
    void aSourceThatRestartsReleasesWhatItOwedAndTheOwnerStartsFromTheSnapshot() {
        for (boolean applied : new boolean[] { false, true }) {
            open();
            decideTheMove();
            world.catchUp(world.b());
            if (applied) {
                world.catchUp(world.a());
            }
            world.mail.clear();
            world.a().crash();
            tick(5);
            assertEquals(List.of(), world.runners(entity), "it may only be slow, for all that B knows");
            world.a().restart();
            world.settle();
            assertEquals(List.of(world.b()), world.runners(entity));
            tick(1);
            assertEquals(1, world.wentBack);
        }
    }

    /** The state got through before the source stopped: its release comes too late to matter. */
    @Test
    void aReleaseAfterTheStateHasComeDoesNotSetTheEntityBack() {
        decideTheMove();
        world.deliverAll();
        world.hand(onlyLetter());
        tick(2);
        var arrival = world.only(B);
        world.a().crash();
        world.a().restart();
        world.catchUp(world.a());
        world.a().tick();
        world.decide(world.log.pendingFrom(A).getLast());
        world.catchUp(world.a());
        world.a().tick();
        var release = world.log.pendingFrom(A).getLast();
        assertEquals(List.of(new Release(entity, 1, null)), release.batch.releases());
        world.decide(release);
        world.decide(arrival);
        world.deliverAll();
        tick(2);
        assertEquals(List.of(world.b()), world.runners(entity));
        assertEquals(0, world.wentBack);
        assertTrue(world.b().applied.getLast()
                                    .skipped()
                                    .contains(new ApplyResult.Skipped(entity, ApplyResult.SkipReason.NOT_AWAITED)));
    }

    /**
     * The closed run's node may be cut off and still run the entity, so its late opening tells the owner nothing.
     */
    @Test
    void aLateOpeningOfTheSourcesRunEndsNoWait() {
        for (boolean lagging : new boolean[] { true, false }) {
            open();
            decideTheMove();
            if (!lagging) {
                world.catchUp(world.a());
                world.mail.clear();
            }
            world.closeRun(A);
            world.catchUp(world.b());
            world.catchUp(world.c());
            tick(3);
            assertOwes(A, 1, awaited(world.b()));
            assertEquals(lagging ? List.of(world.a()) : List.of(), world.runners(entity));
            world.mail.clear();

            // A applies the closure and runs nothing, but it has the state still.
            world.catchUp(world.a());
            assertTrue(world.a().running().isEmpty());
            assertEquals(RunRule.Verdict.AWAITED, world.b().verdict(entity));
            world.hand(onlyLetter());
            assertEquals(List.of(world.b()), world.runners(entity));
            world.settle();
            tick(1);
            assertEquals(0, world.wentBack);
        }
    }

    @Test
    void anEntityThatWaitsIsReassignedToAThirdNodeAndGetsItsStateThere() {
        decideTheMove();
        world.catchUp(world.b());
        world.b().crash();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.settle(world.a(), world.b());
        assertEquals(C, owner(world.c(), entity));
        assertOwes(A, 1, awaited(world.c()), "A still owes it");
        tick(3);
        assertEquals(List.of(world.a()), world.runners(entity), "it has applied nothing and runs the entity");

        world.catchUp(world.a());
        assertEquals(List.of(B, C), world.mail.stream().map(World.Mail::to).toList(), "A applied one move at a time");
        assertFalse(world.hand(world.mail.getFirst()), "B is down");
        world.hand(world.mail.getFirst());
        assertEquals(List.of(world.c()), world.runners(entity));
        world.b().restart();
        world.settle();
        tick(1);
        assertEquals(List.of(world.c()), world.runners(entity));
        assertEquals(0, world.wentBack);
    }

    /** Back at its source, which has applied both moves at once, or the first long before the second. */
    @Test
    void anEntityThatWaitsIsReassignedBackToItsSourceWhichGoesOnFromTheStateItHolds() {
        for (boolean lagging : new boolean[] { true, false }) {
            open();
            decideTheMove();
            world.catchUp(world.b());
            world.b().crash();
            if (!lagging) {
                world.catchUp(world.a());
                tick(2);
                assertEquals(List.of(), world.runners(entity));
            }
            world.c().reassignment = Reassignment.start(B, A, world.c().maps);
            if (lagging) {
                world.settle(world.a(), world.b());
                assertEquals(A, owner(world.c(), entity));
                tick(2);
                assertEquals(List.of(world.a()), world.runners(entity));
            }
            var last = lagging ? age(world.a(), entity) : world.mail.getFirst().message().state().position().y;
            world.settle(world.b());
            assertEquals(List.of(world.a()), world.runners(entity));
            assertTrue(age(world.a(), entity) >= last);
            assertTrue(world.a().maps.ownership().waiting().isEmpty());
            world.b().restart();
            world.settle();
            assertEquals(0, world.wentBack);
        }
    }

    /**
     * Back at its source, the entity runs on from the state that the source held, and is given to a third node before the
     * source's arrival is decided. The source owes the state as it is then, not the one it held.
     * <p>
     * The move to the third node is built by hand, as the maps accept it: {@link Reassignment} would release what the
     * source owes, A's wait included, in the same batch or before it.
     */
    @Test
    void aSourceThatRanOnFromItsOwnStateSendsThePresentOne() {
        for (boolean removed : new boolean[] { false, true }) {
            for (boolean checkpoint : new boolean[] { false, true }) {
                open();
                if (removed) {
                    world.decide(removalWhileTheMoveIsUndecided());
                } else {
                    decideTheMove();
                }
                world.deliverAll();
                world.b().crash();
                world.c().reassignment = Reassignment.start(B, A, world.c().maps);
                world.c().tick();
                world.decide(world.only(C));
                world.deliverAll();
                assertOwes(A, 1, awaited(world.a()));
                assertEquals(removed ? List.of() : List.of(world.a()), world.runners(entity));
                var held = age(world.a(), entity);
                tick(3);
                assertTrue(removed || age(world.a(), entity) == held + 3);
                var last = world.a().store.get(entity).state();

                var now = world.a().maps.ownership().owned(entity).orElseThrow();
                var run = SourceRun.of(world.a().maps.ownership().node(A).orElseThrow().run());
                world.log.append(OwnershipCodec.encode(new Batch(Batch.FORMAT, new BatchId(B, 99, 0), false, List.of(),
                                                                 null, 0, List.of(), List.of(), 0)));
                world.log.append(OwnershipCodec.encode(
                new Batch(Batch.FORMAT, new BatchId(B, 99, 1), false, List.of(), null, 0,
                          List.of(new Move(entity, now.version(), A, C, BUBBLE_C, now.state(), run)), List.of(), 0)));
                world.catchUp(world.c());
                world.mail.clear();
                if (checkpoint) {
                    world.a().restartFrom(world.c().maps.checkpoint(), world.c().log.height());
                } else {
                    world.catchUp(world.a());
                }
                assertOwes(A, 1, awaited(world.a()));
                assertEquals(new HandoverState(entity, 1, removed ? null : last), onlyLetter().message());
                world.settle();
                assertEquals(removed ? List.of() : List.of(world.c()), world.runners(entity));
                assertEquals(removed ? null : C, owner(world.c(), entity));
                assertEquals(0, world.wentBack);
            }
        }
    }

    /**
     * The source has run the entity on from the state that it held, and has fallen behind the log. The entity is moved
     * away and back by an operator, and one checkpoint covers both moves: the state that the source has is the newest
     * there is, and it goes on from that one.
     * <p>
     * The two moves are built by hand. {@link Reassignment} releases what the node it reassigns owes, in the batch of
     * the move or before it, which ends the wait; the maps accept the moves without the releases.
     */
    @Test
    void aSourceReassignedAwayAndBackKeepsItsPresentStateThroughACheckpoint() {
        decideTheMove();
        world.catchUp(world.b());
        world.b().crash();
        world.catchUp(world.c());
        world.c().reassignment = Reassignment.start(B, A, world.c().maps);
        world.c().tick();
        world.decide(world.only(C));
        world.catchUp(world.a());
        var first = age(world.a(), entity);
        tick(3);
        assertEquals(List.of(world.a()), world.runners(entity), "it goes on from the state it held for B");
        assertTrue(age(world.a(), entity) > first);

        // A is behind from here: its arrival is not decided, and the two moves are not applied there.
        world.catchUp(world.c());
        var now = world.c().maps.ownership().owned(entity).orElseThrow();
        var runOfA = SourceRun.of(world.c().maps.ownership().node(A).orElseThrow().run());
        var runOfC = SourceRun.of(world.c().maps.ownership().node(C).orElseThrow().run());
        world.log.append(OwnershipCodec.encode(new Batch(Batch.FORMAT, new BatchId(B, 99, 0), false, List.of(), null, 0,
                                                         List.of(), List.of(), 0)));
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(B, 99, 1), false, List.of(), null, 0,
                  List.of(new Move(entity, now.version(), A, C, BUBBLE_C, now.state(), runOfA)), List.of(), 0)));
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(B, 99, 2), false, List.of(), null, 0,
                  List.of(new Move(entity, now.version() + 1, C, A, BUBBLE_A, now.state(), runOfC)), List.of(), 0)));
        world.catchUp(world.c());
        tick(3);
        assertEquals(List.of(world.a()), world.runners(entity), "it has applied neither move");
        var present = age(world.a(), entity);

        world.a().restartFrom(world.c().maps.checkpoint(), world.c().log.height());
        assertEquals(A, owner(world.a(), entity));
        assertEquals(now.version() + 2, world.a().maps.ownership().version(entity));
        assertOwes(A, 1, awaited(world.a()));
        assertEquals(present, age(world.a(), entity), "not back to the state it held for B");
        assertEquals(List.of(world.a()), world.runners(entity));
        world.settle(world.b());
        assertEquals(List.of(world.a()), world.runners(entity));
        assertTrue(world.a().maps.ownership().waiting().isEmpty());
        assertEquals(0, world.wentBack);
    }

    /**
     * A node that owes a state to itself has started again, so the state is lost. Its stores hold the copy of the
     * snapshot that the first checkpoint gave them. A second checkpoint, after its new run is open, finds the same wait:
     * the copy is not the state, and the node goes on waiting for its release (RDR-025, "Restart").
     */
    @Test
    void aSecondCheckpointDoesNotMakeASnapshotCopyTheStateThatIsOwed() {
        decideTheMove();
        world.catchUp(world.b());
        world.b().crash();
        world.catchUp(world.c());
        world.c().reassignment = Reassignment.start(B, A, world.c().maps);
        world.c().tick();
        world.decide(world.only(C));
        world.catchUp(world.c());

        world.a().crash();
        world.a().restartFromCheckpoint(world.c().maps.checkpoint(), world.c().log.height());
        world.a().tick();
        world.decide(world.only(A));
        world.catchUp(world.a()); // its new run is open, and the release is submitted but not decided
        world.catchUp(world.c());
        var owed = awaited(world.a());
        assertOwes(A, 1, owed);

        world.a().restartFrom(world.c().maps.checkpoint(), world.c().log.height());
        assertEquals(List.of(), world.runners(entity), "it runs the copy as the state that it owes");
        assertFalse(world.a().states.holds(entity, owed), "it holds the copy for sending");

        world.settle(world.b());
        assertEquals(List.of(world.a()), world.runners(entity));
        assertTrue(world.a().maps.ownership().waiting().isEmpty());
    }

    /**
     * A copy of a state message that comes after the tombstone of its entity has been dropped: the map has no record of
     * the entity, so only the node's own memory of the removal tells the copy from a message for a move to come. A
     * caller that uses the identifier again still gets the later entity's state through.
     */
    @Test
    void aLateCopyOfAStateIsNotKeptOnceItsEntityHasLeftTheWorld() {
        decideTheMove();
        world.deliverAll();
        var letter = onlyLetter();
        world.hand(letter);
        world.settle();
        world.b().remove(entity);
        world.settle();
        assertNull(owner(world.b(), entity));
        assertTrue(world.b().maps.ownership().tombstone(entity).isEmpty(), "the tombstone has been dropped");
        assertFalse(world.hand(letter), "a copy of a message about an entity that has left the world");

        var mark = TestNode.state(entity.hashCode() & 0xff);
        world.madeAgain(entity, World.mark(mark));
        world.a().createPastTheMinter(entity, cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        assertEquals(List.of(world.b()), world.runners(entity), "the identifier's later entity arrives");
    }

    /** A checkpoint taken after the tombstone was dropped tells of a removal only by leaving the entity out. */
    @Test
    void aRemovalThatACheckpointLeavesNoTraceOfIsRemembered() {
        decideTheMove();
        world.deliverAll();
        var letter = onlyLetter();
        world.hand(letter);
        world.settle(world.c()); // C has the entity in its maps, and applies nothing more
        world.b().remove(entity);
        world.settle(world.c());
        assertTrue(world.b().maps.ownership().tombstone(entity).isEmpty(), "the tombstone has been dropped");
        assertEquals(B, owner(world.c(), entity));

        world.c().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertNull(owner(world.c(), entity));
        assertFalse(world.c().states.receive(A, letter.message(), world.c().maps), "a copy of a message about it");
    }

    /**
     * A checkpoint that still holds the tombstone, given to a node that has no record of the entity: the tombstone is
     * dropped by a later block, which tells of no removal.
     */
    @Test
    void aRemovalThatACheckpointHoldsATombstoneOfIsRemembered() {
        decideTheMove();
        world.deliverAll();
        var letter = onlyLetter();
        world.hand(letter);
        world.settle();
        world.b().remove(entity);
        world.b().tick();
        world.decide(world.only(B));
        world.catchUp(world.b());

        world.c().crash();
        world.c().restartFromCheckpoint(world.b().maps.checkpoint(), world.b().log.height());
        assertTrue(world.c().maps.ownership().tombstone(entity).isPresent());
        world.settle();
        assertTrue(world.c().maps.ownership().tombstone(entity).isEmpty(), "the tombstone has been dropped");
        assertFalse(world.c().states.receive(A, letter.message(), world.c().maps), "a copy of a message about it");
    }

    /** What a node remembers of removals has a bound: the oldest go first. */
    @Test
    void onlyTheLatestRemovedIdentifiersAreRemembered() {
        var states = new HandoverStates(B);
        var removed = IntStream.rangeClosed(0, HandoverStates.REMOVALS_REMEMBERED)
                               .mapToObj(i -> new ApplyResult.Removed("gone-" + i, A))
                               .toList();
        var result = new ApplyResult(ApplyResult.Status.APPLIED, List.of(), removed, List.of(), List.of(), List.of(),
                                     List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        states.applied(new BatchId(A, 99, 1), result, world.b().outbox, id -> null);
        var maps = world.b().maps;
        assertFalse(states.receive(A, new HandoverState("gone-1", 1, null), maps), "the oldest that is remembered");
        assertFalse(states.receive(A, new HandoverState("gone-" + HandoverStates.REMOVALS_REMEMBERED, 1, null), maps));
        assertTrue(states.receive(A, new HandoverState("gone-0", 1, null), maps), "one more than are remembered");
    }

    /**
     * A restarted source holds only the snapshot copy of an entity that it was given back, and a checkpoint tells it
     * that the map waits for its state: it has none to send, so it releases the entity. Until the release is decided the
     * entity waits, which the world's checks take as a reason only if they do not count the copy as the state.
     */
    @Test
    void aSnapshotCopyAtARestartedSourceIsNotCountedAsItsState() {
        decideTheMove();
        world.catchUp(world.b());
        world.b().crash();
        world.catchUp(world.c());
        world.c().reassignment = Reassignment.start(B, A, world.c().maps);
        world.c().tick();
        world.decide(world.only(C));
        world.a().crash();
        world.a().restart();
        world.catchUp(world.a());
        world.catchUp(world.c());
        assertTrue(world.a().store.containsKey(entity), "the copy that the replayed reassignment made");

        world.a().restartFrom(world.c().maps.checkpoint(), world.c().log.height());
        world.a().tick();
        world.decide(world.log.pendingFrom(A).getLast());
        world.catchUp(world.a());
        world.a().tick();
        world.check();
        assertEquals(List.of(), world.runners(entity), "it waits for its own release");
        world.settle(world.b());
        assertEquals(List.of(world.a()), world.runners(entity));
        assertTrue(world.a().maps.ownership().waiting().isEmpty());
    }

    /** The operator's command goes on until nothing waits for the lost node: a move of it can be decided late. */
    @Test
    void anOperatorsCommandReleasesWhatALateMoveOfTheLostNodeMakesOthersWaitFor() {
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        world.c().reassignment = Reassignment.start(A, C, world.c().maps);
        world.a().crash();
        world.c().tick();
        var first = world.only(C);
        assertEquals(List.of(), first.batch.releases(), "the move is not in the map yet");
        world.decide(move);
        world.decide(first);
        world.settle(world.a());
        assertNull(world.c().reassignment);
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        assertTrue(world.c().maps.ownership().waiting().isEmpty());
        assertEquals(List.of(world.b()), world.runners(entity));
    }

    /** RDR-025, the ownership map: "The owner starts from the snapshot in the map." */
    @Test
    void aStateThatWasNotTakenUpBeforeTheReleaseIsDropped() {
        for (boolean removed : new boolean[] { false, true }) {
            var a = new HandoverState("e", 1, removed ? null : TestNode.state(7));
            var maps = world.p().maps.copy();
            var run = maps.ownership().node(A).orElseThrow().run();
            var states = new HandoverStates(B);
            assertTrue(states.receive(A, a, maps), "early");
            var move = new Batch(Batch.FORMAT, new BatchId(A, run, 1), false, List.of(), null, 0,
                                 List.of(new Move("e", 0, A, B, BUBBLE_B, TestNode.state(1), null)), List.of(), 0);
            var release = new Batch(Batch.FORMAT, new BatchId(A, run, 2), false, List.of(), null, 0, List.of(),
                                    List.of(), List.of(), List.of(new Release("e", 1, null)), 0);
            for (var batch : List.of(move, release)) {
                states.applied(batch.id(), maps.apply(batch, 100), world.b().outbox, id -> TestNode.state(1));
            }
            assertTrue(maps.ownership().waiting().isEmpty());
            assertEquals(List.of(), states.takeUp(maps));
            assertFalse(states.removed("e"));
        }
    }

    /**
     * A's run is closed by a late opening of an older one, whose move of the entity then counts. A has a new run
     * pending; it stops the entity and sends it as it was then, whether blocks or a checkpoint tell it.
     * <p>
     * The older run and its move are built by hand, as the maps accept them: {@link SubmitRule} puts moves only into a
     * batch of a run that is open, so no node here submits sequence 1 of a run whose opening is not applied.
     */
    @Test
    void aSourceWhoseNewRunIsPendingStillHasTheStateItOwes() {
        for (boolean checkpoint : new boolean[] { false, true }) {
            open();
            tick(3);
            world.log.append(OwnershipCodec.encode(new Batch(Batch.FORMAT, new BatchId(A, 99, 0), false, List.of(),
                                                             null, 0, List.of(), List.of(), 0)));
            world.deliverAll();
            tick(1);
            assertEquals(1, world.log.pendingFrom(A).size(), "it asks for a new run");
            assertEquals(List.of(), world.runners(entity));
            var last = world.a().store.get(entity).state();
            world.log.append(OwnershipCodec.encode(
            new Batch(Batch.FORMAT, new BatchId(A, 99, 1), false, List.of(), null, 0,
                      List.of(new Move(entity, 0, A, B, BUBBLE_B, new EntityState(new Point3d(last.position().x, 1, 0.5),
                                                                                 null, last.type(), 0.1f, 1L, null, null,
                                                                                 null), null)), List.of(), 0)));
            world.catchUp(world.b());
            if (checkpoint) {
                world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
            } else {
                world.catchUp(world.a());
            }
            assertEquals(new HandoverState(entity, 1, last), onlyLetter().message());
            world.settle();
            assertEquals(List.of(world.b()), world.runners(entity));
            assertEquals(0, world.wentBack);
        }
    }

    @Test
    void anOwnerDoesNotMoveOnWhatItHasNotGotYet() {
        decideTheMove();
        world.catchUp(world.b());
        world.b().cross(entity, BUBBLE_C);
        assertNull(world.b().tick().newBatch());
        world.catchUp(world.a());
        world.hand(onlyLetter());
        var arrival = world.b().tick().newBatch();
        assertEquals(List.of(new Arrival(entity, 1)), arrival.arrivals());
        assertTrue(arrival.moves().isEmpty(), "the map waits still");
        world.decide(world.only(B));
        world.deliverAll();
        var onward = world.b().tick().newBatch();
        assertEquals(1, onward.moves().size());
        assertEquals(1, onward.moves().getFirst().version());
        world.settle();
        assertEquals(List.of(world.c()), world.runners(entity));
        assertEquals(0, world.wentBack);
    }

    /** An operator's command for a lost source; the source is back before the command is decided, after it, or never. */
    @Test
    void anOperatorReleasesWhatALostSourceOwedAndTheOwnerStartsItOnce() {
        for (var back : List.of("never", "before", "after")) {
            open();
            var stays = world.a().create(cell(1));
            world.a().cross(stays, BUBBLE_C);
            world.settle();
            decideTheMove();
            world.catchUp(world.b());
            world.catchUp(world.c());
            world.a().crash();
            world.c().reassignment = Reassignment.start(A, C, world.c().maps);
            world.c().tick();
            var command = world.only(C);
            assertEquals(List.of(new Release(entity, 1, SourceRun.of(world.c().maps.ownership()
                                                                                   .node(A)
                                                                                   .orElseThrow()
                                                                                   .run()))),
                         command.batch.releases());
            if (back.equals("before")) {
                world.a().restart();
                world.catchUp(world.a());
                world.a().tick();
                world.decide(world.log.pendingFrom(A).getLast());
            }
            world.decide(command);
            world.catchUp(world.b());
            assertEquals(back.equals("before") ? List.of() : List.of(world.b()), world.runners(entity), back);
            tick(1);
            if (back.equals("after")) {
                world.a().restart();
            }
            if (back.equals("never")) {
                world.settle(world.a());
                assertNull(world.c().reassignment, "nothing waits for A: the command is over");
                assertEquals(Reassignment.Progress.DONE, world.c().progress);
            } else {
                world.settle();
                assertNull(world.c().reassignment);
            }
            assertEquals(List.of(world.b()), world.runners(entity), back);
            assertTrue(world.c().maps.ownership().waiting().isEmpty());
            tick(2);
            assertEquals(1, world.wentBack, back + ": started once, from the snapshot");
        }
    }

    /** A is asked to remove the entity while its move is undecided. */
    private ScriptedLog.Submission removalWhileTheMoveIsUndecided() {
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        world.a().crossing.clear();
        world.a().remove(entity);
        world.a().tick();
        assertEquals(RunRule.Verdict.REMOVING, world.a().verdict(entity));
        assertEquals(1, world.log.pendingFrom(A).size(), "the removal waits for the outcome");
        return move;
    }

    @Test
    void anEntityRemovedWhileItsMoveIsUndecidedLeavesTheWorldAtTheTargetIfTheMoveCounts() {
        world.decide(removalWhileTheMoveIsUndecided());
        world.deliverAll();
        assertTrue(onlyLetter().message().removed());
        world.hand(onlyLetter());
        assertEquals(RunRule.Verdict.REMOVING, world.b().verdict(entity));
        var batch = world.b().tick().newBatch();
        assertEquals(List.of(new Removal(entity, 1)), batch.removals());
        assertTrue(batch.arrivals().isEmpty(), "the removal ends the wait");
        world.settle();
        assertNull(owner(world.a(), entity));
        assertEquals(List.of(), world.runners(entity));
        assertEquals(1, world.p().applied.stream().mapToInt(r -> r.removed().size()).sum(), "removed once");
    }

    @Test
    void anEntityRemovedWhileItsMoveIsUndecidedLeavesTheWorldAtTheSourceIfTheMoveIsSkipped() {
        for (boolean movedBefore : new boolean[] { false, true }) {
            open();
            if (movedBefore) {
                entity = world.c().create(cell(3));
                world.c().cross(entity, BUBBLE_A);
                world.settle();
            }
            var move = removalWhileTheMoveIsUndecided();
            // B opens a run that marks it as padding, so the move is skipped.
            world.log.append(OwnershipCodec.encode(
            new Batch(Batch.FORMAT, new BatchId(B, 99, 0), true, List.of(), null, 0, List.of(), List.of(), 0)));
            world.decide(move);
            world.deliverAll();
            assertEquals(RunRule.Verdict.REMOVING, world.a().verdict(entity));
            world.settle();
            assertNull(owner(world.a(), entity));
            assertEquals(List.of(), world.runners(entity));
            assertFalse(world.a().store.containsKey(entity));
            assertFalse(world.a().creations.contains(entity));
        }
    }

    @Test
    void anEntityRemovedWhileItsMoveIsUndecidedLeavesTheWorldAfterAWithdrawalThatWins() {
        for (boolean moveFirst : new boolean[] { false, true }) {
            open();
            var move = removalWhileTheMoveIsUndecided();
            world.a().view.remove(B);
            world.a().tick();
            var withdrawal = world.log.pendingFrom(A).getLast();
            assertEquals(A, withdrawal.batch.moves().getFirst().target());
            world.decide(moveFirst ? move : withdrawal);
            world.decide(moveFirst ? withdrawal : move);
            world.settle();
            assertNull(owner(world.a(), entity));
            assertEquals(List.of(), world.runners(entity));
            assertEquals(1, world.p().applied.stream().mapToInt(r -> r.removed().size()).sum(), "removed once");
        }
    }

    @Test
    void anEntityRemovedAtItsSourceDoesNotComeBackIfTheTargetStopsBeforeItsRemovalIsDecided() {
        world.decide(removalWhileTheMoveIsUndecided());
        world.deliverAll();
        world.hand(onlyLetter());
        world.b().tick();
        world.log.lose(world.only(B));
        world.b().crash();
        world.b().restart();
        world.settle();
        assertNull(owner(world.a(), entity));
        assertEquals(List.of(), world.runners(entity));
    }

    @Test
    void anEntityAtTheDistanceLimitStandsStillUntilItsMoveIsDecidedEitherWay() {
        for (boolean skipped : new boolean[] { false, true }) {
            open();
            world.a().cross(entity, BUBBLE_B);
            world.a().tick();
            var move = world.only(A);
            world.a().crossing.clear();
            tick(2);
            world.a().atLimit.add(entity);
            var at = age(world.a(), entity);
            tick(5);
            assertEquals(RunRule.Verdict.AT_LIMIT, world.a().verdict(entity));
            assertEquals(at, age(world.a(), entity));
            if (skipped) {
                world.log.append(OwnershipCodec.encode(
                new Batch(Batch.FORMAT, new BatchId(B, 99, 0), true, List.of(), null, 0, List.of(), List.of(), 0)));
            }
            world.decide(move);
            world.settle();
            assertEquals(List.of(skipped ? world.a() : world.b()), world.runners(entity));
            tick(1);
            assertEquals(0, world.wentBack);
        }
    }

    @Test
    void aRunningNodeWhoseCheckpointSkipsTheDecisionOnItsMoveStopsTheEntityAndSendsItsState() {
        for (boolean removed : new boolean[] { false, true }) {
            open();
            if (removed) {
                world.decide(removalWhileTheMoveIsUndecided());
            } else {
                decideTheMove();
            }
            world.catchUp(world.b());
            tick(2);
            var last = world.a().store.get(entity).state();
            world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
            assertEquals(List.of(), world.runners(entity));
            assertFalse(world.a().store.containsKey(entity));
            assertEquals(new HandoverState(entity, 1, removed ? null : last), onlyLetter().message());
            world.settle();
            assertEquals(removed ? List.of() : List.of(world.b()), world.runners(entity));
            assertEquals(0, world.wentBack);
        }
    }

    /** The target's own restore: it had the state, or it had got it before it knew of the move. */
    @Test
    void aTargetWhoseCheckpointHoldsTheWaitStartsFromTheStateItIsSentAgain() {
        for (boolean early : new boolean[] { false, true }) {
            open();
            decideTheMove();
            world.catchUp(world.a());
            world.catchUp(world.c());
            if (!early) {
                world.catchUp(world.b());
            }
            world.hand(onlyLetter());
            assertEquals(early ? List.of() : List.of(world.b()), world.runners(entity));
            tick(2);
            world.b().restartFrom(world.c().maps.checkpoint(), world.c().log.height());
            world.settle();
            assertEquals(List.of(world.b()), world.runners(entity));
            tick(1);
            assertEquals(0, world.wentBack);
        }
    }
}
