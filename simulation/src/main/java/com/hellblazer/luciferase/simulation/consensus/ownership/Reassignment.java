/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An operator's reassignment in progress, on the member that took the command (RDR-025, "Reassigning a lost node's
 * entities"): what goes into the next batch, and when the command ends. The command's checks of the Fireflies view are
 * not here: the node makes them when it starts the command and again before its first batch.
 * <p>
 * Besides its moves the command releases the entities whose state the lost node owes to others, in any batch: their
 * owners start them from the snapshots in the map. It does not end while an entity waits for the lost node, because a
 * late move of that node's can start another wait. Its moves leave a wait for a third node as it is.
 * <p>
 * The first batch holds every placement entry and as many moves as fit. Nothing further is made until it is applied.
 * Each later one holds moves only: every entity the map still gives the lost node whose bubble is on the receiving node,
 * as far as they fit. A bubble that somebody else places on the lost node after the first batch is not moved again, so
 * its entities are left out: the log would skip a move to the receiving node every time it was proposed. Every batch
 * names the run the command started with.
 *
 * @param lost         the lost node
 * @param receiver     the node that gets its bubbles and entities
 * @param sourceRun    the lost node's run when the command started
 * @param firstBubbles the bubbles of the first batch's entries
 * @param firstBatch   that batch, or null while none holds the entries
 */
public record Reassignment(Digest lost, Digest receiver, SourceRun sourceRun, List<UUID> firstBubbles,
                           BatchId firstBatch) {

    public enum Progress {
        /** There is something for the next batch. */
        CONTINUE,
        /** A batch of this command is undecided. */
        WAITING,
        /** No move and no release is left to make: every entity the map still gives the lost node is left out. */
        DONE,
        /** The lost node opened another run: what is left was not reassigned. */
        LOST_NODE_RETURNED,
        /** A bubble of the first batch is still on the lost node: its entry was skipped. */
        ENTRY_SKIPPED
    }

    /**
     * @param progress     where the command stands
     * @param entries      placement entries for the next batch
     * @param moves        moves for the next batch
     * @param releases     releases for the next batch
     * @param leftOut      entities of the lost node whose bubble the command cannot move them to: on a third node, or
     *                     placed on the lost node again after the first batch
     * @param reassignment the command from here on
     */
    public record Step(Progress progress, List<PlacementEntry> entries, List<Move> moves,
                       List<Release> releases, List<String> leftOut,
                       Reassignment reassignment) {
    }

    public Reassignment {
        Objects.requireNonNull(lost, "lost");
        Objects.requireNonNull(receiver, "receiver");
        Objects.requireNonNull(sourceRun, "sourceRun");
        firstBubbles = List.copyOf(firstBubbles);
    }

    /** The command, with the lost node's run as the submitter's map shows it now. */
    public static Reassignment start(Digest lost, Digest receiver, OwnershipMaps maps) {
        var run = maps.ownership()
                      .node(lost)
                      .map(n -> SourceRun.of(n.run()))
                      .orElseGet(SourceRun::none);
        return new Reassignment(lost, receiver, run, List.of(), null);
    }

    /** What the next batch of {@code self} should hold. */
    public Step next(Digest self, OwnershipMaps maps, Outbox outbox) {
        var ownership = maps.ownership();
        if (!ownership.matches(lost, sourceRun)) {
            return end(Progress.LOST_NODE_RETURNED, List.of(), this);
        }
        var current = this;
        if (firstBatch != null) {
            if (ownership.isClosed(self, firstBatch.run())) {
                // The first batch died with the submitter's run: what still stands on the lost node is entered again.
                current = new Reassignment(lost, receiver, sourceRun, List.of(), null);
            } else if (!ownership.isApplied(firstBatch)) {
                return end(Progress.WAITING, List.of(), this);
            } else if (firstBubbles.stream()
                                   .anyMatch(b -> maps.placement()
                                                      .get(b)
                                                      .map(e -> e.node().equals(lost))
                                                      .orElse(false))) {
                return end(Progress.ENTRY_SKIPPED, List.of(), this);
            }
        }
        var entries = new ArrayList<PlacementEntry>();
        // Whether this batch is the one that holds the entries, which move the lost node's bubbles with the entities.
        boolean entering = current.firstBatch == null;
        if (entering) {
            var change = new PlacementEntry.Change(lost, sourceRun);
            maps.placement()
                .placedOn(lost)
                .forEach(e -> entries.add(new PlacementEntry(e.bubble(), e.cell(), receiver, change)));
            current = new Reassignment(lost, receiver, sourceRun, entries.stream().map(PlacementEntry::bubble).toList(),
                                       null);
        }
        var moves = new ArrayList<Move>();
        var leftOut = new ArrayList<String>();
        boolean waiting = false;
        for (var item : ownership.entities().entrySet()) {
            var entry = item.getValue();
            if (!entry.owner().equals(lost)) {
                continue;
            }
            var host = maps.placement().get(entry.bubble()).map(PlacementEntry::node).orElse(null);
            if (!receiver.equals(host) && !(entering && lost.equals(host))) {
                leftOut.add(item.getKey());
            } else if (outbox.freezes(item.getKey(), entry.version(), maps)
                       || outbox.moves(item.getKey(), entry.version(), maps)) {
                waiting = true;
            } else {
                moves.add(new Move(item.getKey(), entry.version(), lost, receiver, entry.bubble(), entry.state(),
                                   sourceRun));
            }
        }
        var releases = new ArrayList<Release>();
        for (var id : ownership.waiting()) {
            var wait = ownership.awaited(id).orElseThrow();
            if (!wait.from().equals(lost)) {
                continue;
            }
            var release = new Release(id, wait.version(), sourceRun);
            if (outbox.undecided().stream().anyMatch(b -> b.releases().contains(release))) {
                waiting = true;
            } else {
                releases.add(release);
            }
        }
        var progress = !entries.isEmpty() || !moves.isEmpty() || !releases.isEmpty() ? Progress.CONTINUE
                       : waiting ? Progress.WAITING : Progress.DONE;
        return new Step(progress, List.copyOf(entries), List.copyOf(moves), List.copyOf(releases), List.copyOf(leftOut),
                        current);
    }

    /** After {@link SubmitRule} filled {@code batch}: the one with the entries is the first. */
    public Reassignment filled(Batch batch) {
        if (batch == null || firstBatch != null || batch.placement().isEmpty()) {
            return this;
        }
        return new Reassignment(lost, receiver, sourceRun, firstBubbles, batch.id());
    }

    private Step end(Progress progress, List<String> leftOut, Reassignment reassignment) {
        return new Step(progress, List.of(), List.of(), List.of(), leftOut, reassignment);
    }
}
