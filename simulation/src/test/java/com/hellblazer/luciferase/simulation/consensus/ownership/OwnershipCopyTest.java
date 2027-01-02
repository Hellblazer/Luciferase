/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The copy of a world, which {@link OwnershipExhaustiveScheduleTest} takes where a schedule branches. */
class OwnershipCopyTest {

    /** A world with an entity on its way from A to B: A owes its state, B has it, and a move waits for the log. */
    private static World midHandover() {
        var world = World.open();
        world.holdMail = true;
        var entity = world.a().create(cell(1));
        var next = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.tickAll();
        world.decide(world.only(A));
        world.catchUp(world.a());
        world.a().cross(next, BUBBLE_B);
        world.tickAll();
        world.send(world.a());
        List.copyOf(world.mail).forEach(world::hand);
        assertTrue(world.a().states.held() > 0, "precondition: A holds a state it owes");
        assertTrue(!world.log.pending().isEmpty(), "precondition: a submission waits");
        return world;
    }

    @Test
    void aCopyIsTheWorldItWasTakenFromAndGoesOnAsItDoes() {
        var world = midHandover();

        var copy = world.copy();

        assertEquals(render(world), render(copy));
        for (var each : List.of(world, copy)) {
            each.holdMail = false;
            each.settle();
        }
        assertEquals(render(world), render(copy), "the same steps lead to the same place");
        assertEquals(world.freshRun(), copy.freshRun(), "the two draw the same runs");
        assertEquals(world.a().create(cell(1)), copy.a().create(cell(1)), "and mint the same identifiers");
    }

    @Test
    void whatIsDoneToACopyLeavesTheOriginalAsItWas() {
        var world = midHandover();
        var before = render(world);

        var copy = world.copy();
        copy.holdMail = false;
        copy.settle();
        copy.a().create(cell(1));
        copy.b().crash();

        assertNotEquals(before, render(copy), "precondition: the copy moved on");
        assertEquals(before, render(world));
    }

    @Test
    void aCopiedNodeRefusesToMintInTheTickOfTheOriginalsLastMint() {
        var world = World.open();
        world.a().create(cell(1));

        var copy = world.copy();

        assertThrows(IllegalStateException.class, () -> copy.a().create(cell(1)));
    }

    @Test
    void everyFieldOfWhatIsCopiedIsAccountedFor() throws ClassNotFoundException {
        assertEquals(names("self held received taken gone opened changed allChanged regions"), fields(HandoverStates.class));
        assertEquals(names("self held received backups taken removing warned"), fields(RegionStates.class));
        assertEquals(names("minter ids"), fields(CreatedEntities.class));
        assertEquals(names("log nodes names runs identifiers minted tick checking queued cutOff creators whole "
                           + "wholeCheckpoint replayed unreadable shown everMoved ended openings dead inLog firstAt "
                           + "current closed livesKeptApart lives asked holdMail mail absent handed ageing ages sentAt "
                           + "goBack wentBack departed goneWithARun deleted backups kept saves"), fields(World.class));
        assertEquals(names("self log world padding seed maps outbox states regions confirmed atLimit store copies minter creations "
                           + "rejected reports ended crossing removing removingLife applied refusals reassignment "
                           + "progress view failure openedRuns submitted appliedIds got unreported askedRemovals cuts "
                           + "overtaken givenUpForALaterLife takenRemovals nextRun alive built "
                           + "maxUndecided maxBatchBytes checkpoints leased beatDue markDue loads silent"), fields(TestNode.class));
        assertEquals(names("own repeat lastMint spent"),
                     fields(Class.forName(TestNode.class.getName() + "$Minter")));
        assertEquals(names("pending blocks awaiting ports members decoded"), fields(ScriptedLog.class));
        assertEquals(names("self subscriber cursor stopped whenEnded"), fields(ScriptedLog.Port.class));
        assertEquals(names("from batch bytes future watched"), fields(ScriptedLog.Submission.class));
    }

    private static Set<String> names(String names) {
        return new TreeSet<>(Arrays.asList(names.split(" ")));
    }

    private static Set<String> fields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                     .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                     .map(java.lang.reflect.Field::getName)
                     .collect(Collectors.toCollection(TreeSet::new));
    }

    private static String render(World world) {
        var out = new StringBuilder("tick " + world.tick + " pending " + world.log.pending() + " mail " + world.mail
                                    + " minted " + new TreeSet<>(world.minted));
        for (var height = 1; height <= world.log.height(); height++) {
            out.append('\n').append(world.log.batches(height));
        }
        for (var node : world.nodes.values()) {
            out.append('\n')
               .append(node)
               .append(node.log.height())
               .append(HexFormat.of().formatHex(node.checkpoint()))
               .append(node.outbox)
               .append(node.states)
               .append(node.store)
               .append(node.copies)
               .append(node.creations.snapshot().ids())
               .append(node.crossing)
               .append(node.ended)
               .append(node.openedRuns);
        }
        return out.toString();
    }
}
