/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a node of a direct world can say in the log about a backup of its own. The log cannot see what a backup holds or
 * who has it, and takes what the node says, so {@link DirectBackups#confirmation} says only what the node has from what it
 * sent and from the answers to that.
 */
@Timeout(60)
class DirectConfirmationTest {

    private static final UUID A = DirectHarness.region(0);

    private static DirectHarness world() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        return h;
    }

    private static List<Digest> view(DirectHarness h) {
        return IntStream.range(0, h.size()).mapToObj(i -> h.node(i).self()).toList();
    }

    private static Optional<RegionItems> confirmation(DirectHarness.Node node) {
        return node.backups().confirmation(node.maps());
    }

    /**
     * A newer backup is made and never sent. What the node can say names the backup that the keepers have, with them, and
     * so the region is started again from a backup that somebody has.
     */
    @Test
    void aNewerBackupThatWasNeverSentIsNotWhatTheNodeSays() {
        var h = world();
        h.born(0, A, "e", "v0");
        var sent = h.confirmed(0);
        var node = h.node(0);
        var before = confirmation(node).orElseThrow();
        assertEquals(sent.name(), before.confirmed());

        h.born(0, A, "f", "v0");
        var newer = h.backup(0);
        assertTrue(newer.backup().name().tick() > sent.name().tick());

        assertEquals(before, confirmation(node).orElseThrow(), "the same name, with the same keepers");
        h.evict(0);
        h.takeOver(0, 1);
        h.readAll();
        var wait = h.head().placement().hosting(A).orElseThrow().awaited();
        assertEquals(sent.name(), wait.backup());
        assertTrue(h.copy(new BaseName(wait.from(), wait.run(), wait.backup())).isPresent(), "a member has it");
    }

    /**
     * A backup that was only made cannot be confirmed: not one that was never given to the node's backups, not one that
     * they sent to nobody, and not one that was sent and that the keepers have not answered.
     */
    @Test
    void aBackupThatWasMadeAndNeverSentCannotBeConfirmed() {
        var h = new DirectHarness(5, 1);
        var node = h.node(0);
        var first = h.backup(0);
        assertEquals(Optional.empty(), confirmation(node));

        var alone = node.backups().made(first.annotated(), node.maps(), List.of(node.self()));
        assertTrue(alone.isEmpty(), "too few to keep it");
        assertEquals(Optional.empty(), confirmation(node));

        assertFalse(node.backups().made(h.backup(0).annotated(), node.maps(), view(h)).isEmpty());
        assertEquals(Optional.empty(), confirmation(node), "no keeper has answered");
    }

    /** A backup that the node made in an earlier run is not one of its present run. */
    @Test
    void aBackupOfAnEarlierRunCannotBeConfirmed() {
        var h = world();
        var old = h.backup(0);
        h.evict(0);
        h.takeOver(0, 1);
        h.readAll();
        var node = h.node(0);
        assertEquals(Optional.empty(), confirmation(node), "the maps have ended the run of all that it has");
        h.restart(0);
        h.readAll();

        assertEquals(List.of(), node.backups().made(old.annotated(), node.maps(), view(h)));
        assertEquals(Optional.empty(), confirmation(node));

        assertTrue(h.backUpOnItsOwn(0));
        var confirmed = confirmation(node).orElseThrow();
        assertEquals(List.of(), node.backups().made(old.annotated(), node.maps(), view(h)));
        assertEquals(confirmed, confirmation(node).orElseThrow(), "nor does it replace what the present run has");
    }

    /** One node's backup is not taken by the backups of another. */
    @Test
    void aBackupOfAnotherNodeCannotBeConfirmed() {
        var h = world();
        var of0 = h.backup(0);
        var node = h.node(1);
        var before = confirmation(node);

        assertThrows(IllegalArgumentException.class,
                     () -> node.backups().made(of0.annotated(), node.maps(), view(h)));

        assertEquals(before, confirmation(node));
    }

    /** Gives the backup to the node's backups. */
    private static List<Backups.Send> give(DirectHarness h, Backup backup) {
        var node = h.node(0);
        return node.backups().made(backup, node.maps(), view(h));
    }

    /** Each keeper that was sent the backup keeps it and answers. */
    private static void answer(DirectHarness h, List<Backups.Send> sends) {
        var node = h.node(0);
        for (var send : sends) {
            var keeper = h.node(h.indexOf(send.target()));
            for (var reply : keeper.backups()
                                   .keep(node.self(), (Backup) send.message(), keeper.run(), keeper.maps())) {
                node.backups().kept(keeper.self(), (BackupKept) reply.message(), node.maps());
            }
        }
    }

    /**
     * A keeper's answer names a backup by its tick and height only. So a second backup under a tick that was taken is
     * refused, and so is one under an earlier tick: the answers for the first would count for it. A refused one changes
     * neither what is confirmed nor which answers are awaited.
     */
    @Test
    void anotherBackupUnderATickThatIsNotAboveTheLastIsRefused() {
        var h = world();
        var full = h.backup(0).backup();
        var lacking = new Backup(full.node(), full.run(), full.name(), List.of(), full.given(), full.states(),
                                 full.bases());
        var node = h.node(0);
        var before = node.backups().confirmed(node.run());
        var sends = give(h, lacking);

        assertThrows(IllegalArgumentException.class, () -> give(h, full));
        assertEquals(before, node.backups().confirmed(node.run()), "the confirmed one stays");
        answer(h, sends);

        assertEquals(Map.of(), node.backups().confirmed(node.run()).regions(), "what the keepers have");
        assertEquals(full.name(), node.backups().confirmed(node.run()).name());

        var later = h.backup(0).backup();
        give(h, later);
        assertThrows(IllegalArgumentException.class, () -> give(h, lacking));
    }

    /** The same backup given again is sent again, and an answer to either sending counts. */
    @Test
    void theSameBackupGivenAgainIsSentAgain() {
        var h = world();
        var backup = h.backup(0).backup();
        var first = give(h, backup);

        var again = give(h, backup);

        assertFalse(again.isEmpty());
        assertEquals(first, again);
        answer(h, again);
        var node = h.node(0);
        assertEquals(backup.name(), node.backups().confirmed(node.run()).name());
    }

    /** The tick has to rise within a run only: the next run of the same instance counts from one again. */
    @Test
    void theNextRunCountsItsTicksAfresh() {
        var h = world();
        var backup = h.backup(0).backup();
        give(h, backup);
        var first = new Backup(backup.node(), backup.run() + 1, new BackupName(1, backup.name().height()), List.of(),
                               List.of(), List.of());
        assertTrue(backup.name().tick() > first.name().tick());

        assertFalse(give(h, first).isEmpty());
    }

    /**
     * The rule for the arrivals, which {@link SubmitRule} takes too: a region that the backup has at another epoch than
     * the node hosts it at gets none.
     */
    @Test
    void aRegionThatTheBackupHasAtAnotherEpochGetsNoArrival() {
        var h = world();
        h.evict(0);
        h.takeOver(0, 1);
        h.readAll();
        var node = h.node(1);
        long epoch = h.head().placement().hosting(A).orElseThrow().epoch();
        var name = new BackupName(9, 9);

        assertEquals(List.of(new RegionArrival(A, epoch, 9)),
                     new SubmitRule.Confirmed(name, Map.of(A, epoch)).arrivals(node.maps()));
        assertEquals(List.of(),
                     new SubmitRule.Confirmed(name, Map.of(A, epoch - 1)).arrivals(node.maps()));
    }
}
