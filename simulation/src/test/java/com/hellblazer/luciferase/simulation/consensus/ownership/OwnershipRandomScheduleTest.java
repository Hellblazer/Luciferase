/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-025, "Test Plan": randomized. Four nodes, entities going back and forth between three of them, with seeded loss,
 * repetition and lag, and now and then a removal, a cancelled submission, a restart (from the log or from another node's
 * checkpoint), a change of a view or of CHOAM's members, an operator's reassignment of a stopped node, an identifier
 * made twice, and limits small enough to cut batches. I1, I4 (a batch that is repeated or late) and I6 are checked at
 * every step, and so is the safety half of I3: no batch is left that nobody will submit. Every hundred steps, and at
 * the end, the losses stop and I3, I2 and I5 are asserted. A failure names its seed.
 * <p>
 * A second search adds what can leave a node holding a move or removal of an identifier's earlier life
 * (Luciferase-ut59r): a late opening that closes a running node's run, a checkpoint restored into a running node, more
 * removals, and an identifier made again by its creator once the log has forgotten it. Now and then one host falls
 * behind: it gets no block until it wakes, by catching up or by a checkpoint. While it is behind, the removals go for
 * what it holds and an identifier made again is sent to it, and the others may go on until nothing is left to do. The
 * search fails if a move or removal of one life takes effect on another in a schedule it reaches. State messages of an
 * earlier life are gone when the identifier is made again, and no node has a state of it left: either would be taken for
 * the new life's ({@link HandoverStates}). It reassigns only stopped hosts and gives each life its own mark.
 * <p>
 * The first two searches name their entities themselves ({@link TestNode#createPastTheMinter}), "e0", "e1" and so on,
 * and an identifier is made again as a caller that breaks the minting rule would make it.
 * <p>
 * A third search has the same disturbances and no such caller: every entity comes from its node's
 * {@link CreatedEntities}. Where the second would make a forgotten identifier again, this one creates through the
 * node's own path, and every node forgets its removed entities, over restarts, checkpoint joins and restores into a
 * running node.
 * <p>
 * The fourth search adds backups, regions that nodes give away, and nodes that find each other silent and take over from
 * one another. The first three have no backups: what a closed run had and the maps do not have is lost there.
 */
@Timeout(60)
class OwnershipRandomScheduleTest {

    private static final int STEPS = 400;

    /** Totals over all seeds, so that the run cannot pass without having done anything. */
    private long moves;
    private long removals;
    private long restarts;
    private long lost;
    private long withdrawals;
    private long reassigned;
    private long duplicates;
    private long checkpoints;
    private long cuts;
    private long viewChanges;
    private long late;
    private boolean reusing;
    /** The third search: the second's disturbances, and nothing made past the minter. */
    private boolean minting;
    /** The fourth search: nodes make backups, regions are given away, and the others evict a host that has stopped. */
    private boolean regions;
    private long given;
    private final Map<String, Long> saves = new TreeMap<>();
    private long evictions;
    private long restored;
    private long afterForgetting;
    private int next;
    private long madeAgain;
    private long overtaken;
    private long forALaterLife;
    private long closings;
    private long liveRestores;
    private long arrivals;
    private long releases;
    private long stoppedAtLimit;
    private long wentBack;
    /** State messages that came a second time, and those of them that were refused. */
    private long repeatedMail;
    private long refusedMail;
    private long lostMail;
    /** Copies of state messages that may come again at any time. */
    private List<World.Mail> copies;
    /** The host that gets no block, in the second search; or null. */
    private TestNode behind;

    private World          world;
    private List<TestNode> hosts;

    private void run(long seed) {
        var random = new Random(seed);
        var post = new Random(~seed);
        world = World.unopened(seed);
        world.settle();
        world.livesKeptApart = reusing || minting;
        world.ageing = true;
        world.holdMail = true;
        world.backups = regions;
        // An identifier made again has two lives, which the check of the saves cannot tell apart.
        world.saves = reusing ? null : new SaveCheck(world);
        copies = new ArrayList<>();
        hosts = List.of(world.a(), world.b(), world.c());
        behind = null;
        var bubbles = List.of(BUBBLE_A, BUBBLE_B, BUBBLE_C);
        var all = List.of(A, B, C, P);
        var ids = new ArrayList<String>();
        var removed = new HashSet<String>();
        var again = new HashSet<String>();
        next = 0;
        for (int i = 0; i < 6; i++) {
            ids.add(newEntity(hosts.get(i % 3), cell(i % 3 + 1)));
        }
        for (int step = 1; step <= STEPS; step++) {
            var host = hosts.get(random.nextInt(3));
            var opened = host.alive && host.outbox.isOpen(host.self, host.maps);
            var choice = random.nextInt(reusing || minting ? 160 : 130);
            if (choice < 12) {
                var running = List.copyOf(host.running());
                for (int i = random.nextInt(4); i >= 0 && !running.isEmpty(); i--) {
                    host.cross(running.get(random.nextInt(running.size())), bubbles.get(random.nextInt(3)));
                }
            } else if (choice < 14 || choice >= 146 && choice < 154) {
                var running = List.copyOf(host.running());
                if (behind != null && behind != host && running.stream().anyMatch(behind.store::containsKey)) {
                    running = running.stream().filter(behind.store::containsKey).toList();
                }
                if (!running.isEmpty()) {
                    var id = running.get(random.nextInt(running.size()));
                    host.crossing.remove(id);
                    host.remove(id);
                }
            } else if (choice >= 154) {
                fallBehindOrWake(random, host, ids, again, all);
            } else if (choice >= 140) {
                // A host makes again an entity of its own that the log has removed and forgotten.
                var forgotten = !opened || host.ownCell() == null || host.log.behind() ? List.<String>of() : ids.stream()
                                                                                      .filter(id -> !world.repeated(id)
                                                                                                    && !host.store.containsKey(
                                                                                      id) && world.forgotten(id,
                                                                                                             host.self))
                                                                                      .toList();
                if (!forgotten.isEmpty()) {
                    var id = forgotten.get(random.nextInt(forgotten.size()));
                    var mark = 1000.0 + ++madeAgain;
                    if (minting) {
                        // Where an identifier could be used again, the node's own path gives a new one.
                        id = host.create(host.ownCell(), TestNode.state(mark));
                        assertFalse(ids.contains(id), "made again: " + id);
                        ids.add(id);
                        afterForgetting++;
                    } else {
                        madeAgain(id, mark);
                        host.crossing.remove(id);
                        host.createPastTheMinter(id, host.ownCell(), TestNode.state(mark));
                        again.add(id);
                    }
                    host.cross(id, bubbles.get(behind == null ? random.nextInt(3) : hosts.indexOf(behind)));
                }
            } else if (choice >= 137) {
                if (host.alive) {
                    world.closeRun(host.self);
                    closings++;
                }
            } else if (choice >= 130) {
                var donor = List.copyOf(world.nodes.values()).get(random.nextInt(4));
                if (donor != host && donor.alive && host.alive && donor.log.height() > host.log.height()) {
                    host.restartFrom(donor.maps.checkpoint(), donor.log.height());
                    liveRestores++;
                }
            } else if (choice >= 122) {
                if (opened && host.ownCell() != null && host.running().size() + 1 < 8) {
                    ids.add(newEntity(host, host.ownCell()));
                }
            } else if (choice < 40) {
                suspect(host);
                host.tick();
            } else if (choice < 65) {
                var pending = world.log.pending();
                if (!pending.isEmpty()) {
                    var submission = pending.get(random.nextInt(pending.size()));
                    var fate = random.nextInt(100);
                    if (fate < 15) {
                        world.log.lose(submission);
                    } else if (fate < 25) {
                        world.log.cancel(submission);
                    } else {
                        var height = world.decide(submission);
                        if (random.nextInt(100) < 20) {
                            world.log.repeat(height);
                        }
                    }
                }
            } else if (choice < 68) {
                if (world.log.height() > 0) {
                    world.log.repeat(1 + random.nextInt(world.log.height()));
                }
            } else if (choice < 99) {
                var node = List.copyOf(world.nodes.values()).get(random.nextInt(4));
                for (int i = random.nextInt(4); i >= 0 && node != behind && node.alive && node.log.behind(); i--) {
                    world.deliver(node);
                }
            } else if (choice < 100) {
                if (host.alive) {
                    host.crash();
                    host.restart();
                    restarts++;
                }
            } else if (choice < 104) {
                var node = List.copyOf(world.nodes.values()).get(random.nextInt(4));
                var member = all.get(random.nextInt(4));
                if (!member.equals(node.self)) {
                    if (!node.view.remove(member)) {
                        node.view.add(member);
                    }
                    viewChanges++;
                }
            } else if (choice < 105) {
                world.log.members(random.nextInt(4) > 0 ? all : all.subList(0, 3));
            } else if (choice < 106) {
                // The target of an undecided move leaves its source's view; a fifth member keeps the view at four.
                var move = host.outbox.undecided()
                                      .stream()
                                      .flatMap(b -> b.moves().stream())
                                      .flatMap(m -> host.maps.placement().get(m.targetBubble()).stream())
                                      .map(PlacementEntry::node)
                                      .filter(target -> !target.equals(host.self))
                                      .findFirst();
                if (move.isPresent() && host.view.remove(move.get())) {
                    if (random.nextBoolean()) {
                        host.view.add(World.digest("fifth"));
                    }
                    viewChanges++;
                }
            } else if (choice < 108) {
                var stopped = hosts.stream().filter(n -> !n.alive).findFirst();
                if (opened && host.reassignment == null && stopped.isPresent()) {
                    host.reassignment = Reassignment.start(stopped.get().self, host.self, host.maps);
                }
            } else if (choice < 110 && !minting) {
                // A second entity under an identifier that no block has shown yet, and both are sent on their way.
                var id = ids.get(ids.size() - 1 - random.nextInt(Math.min(3, ids.size())));
                if (opened && host.ownCell() != null && !world.moved(id) && !world.madeBy(id, host.self) && !host.store.containsKey(id)
                    && host.maps.ownership().creator(id).isEmpty()) {
                    host.createPastTheMinter(id, host.ownCell());
                    host.cross(id, bubbles.get(random.nextInt(3)));
                    hosts.stream()
                         .filter(n -> n != host && n.store.containsKey(id))
                         .forEach(n -> n.cross(id, bubbles.get(random.nextInt(3))));
                }
            } else if (choice < 112) {
                var donor = List.copyOf(world.nodes.values()).get(random.nextInt(4));
                if (random.nextBoolean() && donor != host && donor.alive && host.alive) {
                    var checkpoint = donor.maps.checkpoint();
                    var height = donor.log.height();
                    host.crash();
                    host.restartFromCheckpoint(checkpoint, height);
                    restarts++;
                    checkpoints++;
                }
            } else if (choice < 115) {
                host.maxBatchBytes = new int[] { 200, 400, 256 * 1024 }[random.nextInt(3)];
                host.maxUndecided = new int[] { 1, 3, 16 }[random.nextInt(3)];
            } else if (choice < 118) {
                if (random.nextInt(3) == 0 && host.alive && hosts.stream().allMatch(n -> n.alive)) {
                    host.crash();
                }
            } else {
                var stopped = hosts.stream().filter(n -> !n.alive).findFirst();
                if (stopped.isPresent() && random.nextInt(4) == 0) {
                    stopped.get().restart();
                    restarts++;
                }
            }
            deliverMail(post);
            if (post.nextInt(20) == 0 && host.alive) {
                toggleTheLimit(post, host);
            }
            if (regions && post.nextInt(20) == 0) {
                giveARegion(post, host);
            }
            world.check();
            assertNoBatchIsForgotten();
            if (step % 100 == 0) {
                behind = null;
                quiesce(all);
            }
        }

        var maps = world.a().maps;
        if (minting) {
            assertEquals(ids.size(), new HashSet<>(ids).size(), () -> "an identifier given twice: " + ids);
            assertTrue(ids.stream().noneMatch(world::repeated), "one identifier made by two nodes");
            assertNoDeadIdentifierIsKept();
        }
        maps.ownership().entities().forEach((id, entry) -> {
            if (!world.repeated(id)) {
                assertEquals(List.of(world.node(entry.owner())), world.runners(id),
                             () -> "I2: " + id + " and its owner " + world.name(entry.owner()));
            }
        });
        // A removal asked of a node that then stopped may never reach the log; one that did is final.
        // An undecided move of one that was to be deleted may have counted after its node stopped.
        world.deleted.stream().filter(id -> !world.moved(id)).forEach(removed::add);
        removed.addAll(world.departed);
        world.p().applied.forEach(result -> result.removed().forEach(r -> removed.add(r.entityId())));
        for (var id : ids) {
            // Of one made again, "removed" and "lost" speak of a life that is over: the steps have checked it.
            if (world.repeated(id) || again.contains(id)) {
                continue;
            }
            boolean run = !world.runners(id).isEmpty();
            if (removed.contains(id)) {
                assertFalse(run, () -> id + " was removed and is run");
            } else if (!run) {
                assertTrue(world.goneWithARun.contains(id), () -> "I2: " + id + " is lost, not with a run");
                lost++;
            }
        }
        for (var result : world.p().applied) {
            for (var moved : result.moved()) {
                if (moved.now().owner().equals(moved.from())) {
                    withdrawals++;
                } else {
                    moves++;
                }
            }
            reassigned += result.regions().stream().filter(c -> !c.from().equals(c.host())).count();
            restored += result.regions()
                              .stream()
                              .filter(c -> c.now().awaited() != null && c.now().awaited().backup() != null)
                              .count();
            evictions += result.evicted().size();
            removals += result.removed().size();
            for (var settled : result.settled()) {
                if (settled.released()) {
                    releases++;
                } else {
                    arrivals++;
                }
            }
        }
        wentBack += world.wentBack;
        duplicates += world.p().reports.stream().filter(r -> r.startsWith("duplicate ")).count();
        hosts.forEach(h -> {
            cuts += h.cuts;
            overtaken += h.overtaken;
            forALaterLife += h.givenUpForALaterLife;
        });
        late += world.repeatedOrLate();
        if (world.saves != null) {
            world.saves.addTo(saves);
        }
    }
















    private void madeAgain(String entityId, double mark) {
        world.madeAgain(entityId, mark);
        copies.removeIf(m -> m.message().entityId().equals(entityId));
    }

    /** State messages are lost, come late, and come twice, also long after they were of use. */
    private void deliverMail(Random post) {
        if (!world.mail.isEmpty() && post.nextInt(4) == 0) {
            var letter = world.mail.get(post.nextInt(world.mail.size()));
            var fate = post.nextInt(100);
            if (fate < 25) {
                world.mail.remove(letter);
                lostMail++;
                return;
            }
            if (fate < 50) {
                copies.add(letter);
            }
            world.hand(letter);
        } else if (!copies.isEmpty() && post.nextInt(20) == 0) {
            repeatedMail++;
            if (!world.hand(copies.get(post.nextInt(copies.size())))) {
                refusedMail++;
            }
        }
    }

    /** The host finds each stopped host silent, if this search evicts them. */
    private void suspect(TestNode host) {
        if (regions) {
            host.silent = hosts.stream()
                               .filter(n -> !n.alive)
                               .flatMap(n -> host.maps.ownership()
                                                      .node(n.self)
                                                      .map(o -> new Silent(n.self, o.run(), o.beats()))
                                                      .stream())
                               .toList();
        }
    }

    /** The host gives a region that it has to another one, which may have stopped or be about to. */
    private void giveARegion(Random post, TestNode host) {
        if (!host.alive || !host.outbox.isOpen(host.self, host.maps) || host.ownCell() == null) {
            return;
        }
        // RDR-025, "Moving a region", step 2.
        var ownership = host.maps.ownership();
        if (host.confirmed == null || host.outbox.undecided().stream().anyMatch(b -> !b.moves().isEmpty())
            || ownership.waiting().stream().anyMatch(id -> host.self.equals(World.owner(host, id)))) {
            return;
        }
        var region = host.maps.placement().covering(host.ownCell()).orElseThrow().bubble();
        var target = hosts.get(post.nextInt(3));
        if (target != host) {
            world.give(region, host, target.self, 1_000_000 + ++given);
        }
    }

    /** An entity comes to stand at the distance limit, or is back from it. */
    private void toggleTheLimit(Random post, TestNode host) {
        var held = List.copyOf(host.store.keySet());
        if (held.isEmpty()) {
            return;
        }
        var id = held.get(post.nextInt(held.size()));
        if (!host.atLimit.remove(id)) {
            host.atLimit.add(id);
            if (host.verdict(id) == RunRule.Verdict.AT_LIMIT) {
                stoppedAtLimit++;
            }
        }
    }

    /**
     * A host with a batch of its own on the way falls behind, sometimes with its run closed at once; the one behind
     * wakes now and then, by catching up or by the checkpoint of a node that has the whole log.
     */
    private void fallBehindOrWake(Random random, TestNode host, List<String> ids, Set<String> again,
                                  List<Digest> all) {
        if (behind == null) {
            if (host.alive && !host.outbox.undecided().isEmpty()) {
                behind = host;
                world.log.pendingFrom(host.self).forEach(s -> {
                    if (random.nextBoolean()) {
                        world.decide(s);
                    }
                });
                if (random.nextBoolean()) {
                    world.closeRun(host.self);
                    closings++;
                }
            }
        } else if (random.nextInt(3) > 0) {
            // The others go on without it, which is what ends a life and makes room for the next.
            world.settle(behind);
            makeAgainWhatIsHeld(random, ids, again, all);
        } else {
            var donor = hosts.stream()
                             .filter(n -> n != behind && n.alive && n.log.height() > behind.log.height())
                             .max(Comparator.comparingLong(n -> n.log.height()));
            if (random.nextBoolean() && behind.alive && donor.isPresent()) {
                behind.restartFrom(donor.get().maps.checkpoint(), donor.get().log.height());
                liveRestores++;
            }
            behind = null;
        }
    }

    /**
     * An identifier that the one behind holds a move or removal of, and that its creator may make again, is made again
     * and passed on until the one behind owns it at the version held: the state in which an item taken up for the
     * earlier life looks as if it were for this one.
     */
    private void makeAgainWhatIsHeld(Random random, List<String> ids, Set<String> again, List<Digest> all) {
        if (minting) {
            return;
        }
        var held = new HashMap<String, Long>();
        behind.outbox.undecided().forEach(b -> {
            b.moves().forEach(m -> held.put(m.entityId(), m.version()));
            b.removals().forEach(r -> held.put(r.entityId(), r.version()));
        });
        behind.outbox.heldRemovals().forEach(r -> held.put(r.entityId(), r.version()));
        var others = hosts.stream().filter(n -> n != behind && n.alive && n.outbox.isOpen(n.self, n.maps)).toList();
        for (var id : ids) {
            long version = held.getOrDefault(id, 0L);
            var creator = others.stream()
                                .filter(n -> !n.store.containsKey(id) && world.forgotten(id, n.self))
                                .findFirst();
            if (version == 0 || world.repeated(id) || creator.isEmpty()) {
                continue;
            }
            var holder = creator.get();
            var mark = 1000.0 + ++madeAgain;
            madeAgain(id, mark);
            holder.crossing.remove(id);
            holder.createPastTheMinter(id, cell(hosts.indexOf(holder) + 1), TestNode.state(mark));
            again.add(id);
            others.forEach(n -> n.view.addAll(all));
            for (long next = 1; next <= version && holder.store.containsKey(id); next++) {
                var from = holder;
                var to = next == version ? behind : others.stream().filter(n -> n != from).findFirst().orElse(null);
                if (to == null) {
                    return;
                }
                holder.cross(id, List.of(BUBBLE_A, BUBBLE_B, BUBBLE_C).get(hosts.indexOf(to)));
                world.settle(behind);
                holder = to;
            }
            return;
        }
    }

    /** I3 between two steps: each batch that is not applied or closed is pending, on its way, or to be sent again. */
    private void assertNoBatchIsForgotten() {
        var pending = new HashSet<BatchId>();
        world.log.pending().forEach(s -> pending.add(s.batch.id()));
        for (var node : world.nodes.values()) {
            if (!node.alive) {
                continue;
            }
            for (var batch : node.submitted) {
                var id = batch.id();
                if (node.appliedIds.contains(id) || node.maps.ownership().isClosed(node.self, id.run())
                    || node.maps.ownership().isApplied(id)) {
                    continue;
                }
                assertTrue(pending.contains(id) || node.ended.contains(id) || world.heightOf(id) > node.log.height(),
                           () -> "I3: " + node + " has " + id + " and nothing will send it again");
            }
        }
    }

    /**
     * No more loss: the views are whole again and everything pending is decided until nothing moves, first with the
     * stopped nodes still stopped, so that a reassignment goes on, then with them back.
     */
    private void quiesce(List<Digest> all) {
        world.log.members(all);
        for (var node : world.nodes.values()) {
            node.view.addAll(all);
            node.crossing.clear();
            node.atLimit.clear();
            node.maxBatchBytes = 256 * 1024;
            node.maxUndecided = 16;
        }
        for (int i = 0; i < 2; i++) {
            hosts.forEach(this::suspect);
            world.tickAll();
        }
        world.settle();
        for (var host : hosts) {
            if (!host.alive) {
                host.restart();
                restarts++;
            }
        }
        world.settle();
        world.assertMapsEqual();
        for (var node : world.nodes.values()) {
            assertTrue(node.maps.ownership().waiting().isEmpty(),
                       () -> "I3: the map still waits for the states of " + node.maps.ownership().waiting());
            for (var region : node.maps.placement().entries()) {
                assertNull(node.maps.placement().hosting(region.bubble()).orElseThrow().awaited(),
                           () -> "I3: a region still waits for its state: " + node.maps.placement());
            }
            assertTrue(node.regions.held().isEmpty(), () -> "I3: " + node + " still holds " + node.regions);
            assertEquals(0, node.states.held(), () -> "I3: " + node + " still holds " + node.states);
            assertTrue(node.outbox.undecided().isEmpty(), () -> "I3: " + node + " " + node.outbox.undecided());
            assertTrue(node.outbox.heldRemovals().isEmpty(),
                       () -> "I3: " + node + " holds " + node.outbox);
            for (var id : node.store.keySet()) {
                // A second entity of one identifier is rejected for good: it is not frozen, it has no owner to reach.
                var verdict = node.verdict(id);
                if (world.repeated(id) && (verdict == RunRule.Verdict.REJECTED_IDENTIFIER
                                           || verdict == RunRule.Verdict.OTHER_OWNER
                                           || verdict == RunRule.Verdict.REMOVED)) {
                    continue;
                }
                assertEquals(RunRule.Verdict.RUN, verdict, () -> "I3: " + id + " frozen at " + node);
            }
        }
    }

    /** A new entity of the host's: under the node's own path in the third search, else under the search's next name. */
    private String newEntity(TestNode host, TetreeKey<?> cell) {
        if (minting) {
            return host.create(cell);
        }
        var id = "e" + next++;
        host.createPastTheMinter(id, cell);
        return id;
    }

    /**
     * A node holds as created only what is still in the world: an entity that moved and was not removed, or one that
     * never moved and that it still has.
     */
    private void assertNoDeadIdentifierIsKept() {
        for (var node : world.nodes.values()) {
            var ownership = node.maps.ownership();
            for (var id : node.creations.snapshot().ids()) {
                assertTrue(ownership.owned(id).isPresent()
                           || ownership.creator(id).isEmpty() && node.store.containsKey(id),
                           () -> node + " keeps " + id + ", which has left the world");
            }
        }
    }

    private String runSeeds(int seeds) {
        for (long seed = 1; seed <= seeds; seed++) {
            try {
                run(seed);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        return "moves " + moves + " removals " + removals + " restarts " + restarts + " lost " + lost
               + " withdrawals " + withdrawals + " reassigned " + reassigned + " duplicates " + duplicates + " checkpoints " + checkpoints + " cuts " + cuts
               + " viewChanges " + viewChanges + " late " + late + " arrivals " + arrivals + " releases " + releases
               + " wentBack " + wentBack + " stoppedAtLimit " + stoppedAtLimit + " lostMail " + lostMail
               + " repeatedMail " + repeatedMail + " refusedMail " + refusedMail;
    }

    /** The search has put whole worlds together from the nodes' parts, among them some with each of these. */
    private void assertSaved(String... seen) {
        assertTrue(saves.get("complete") > 1000 && saves.get("ages") > 300 && saves.get("toldOfAMissingPart") > 1000,
                   saves::toString);
        for (var what : seen) {
            assertTrue(saves.get(what) > 50, () -> what + ": " + saves);
        }
    }

    @Test
    void fourNodesWithSeededLossRepetitionAndLagKeepTheInvariants() {
        // 200 seeds, as the other searches: a withdrawal that counts is a few in 100 seeds, and 60 can hold none.
        var counts = runSeeds(200);
        System.out.println("RANDOM " + counts + " saves " + saves);
        assertTrue(moves > 600 && removals > 100 && restarts > 200 && withdrawals > 0 && reassigned > 0
                   && duplicates > 0 && checkpoints > 0 && cuts > 0 && viewChanges > 0
                   && late > 0 && arrivals > 500 && releases > 50 && wentBack > 50 && stoppedAtLimit > 0
                   && lostMail > 0 && refusedMail > 0, counts);
        assertSaved("onTheirWay", "leaving");
    }

    @Test
    void anIdentifierMadeAgainDoesNotTakeOnWhatWasMeantForItsEarlierLifeInTheSchedulesSearched() {
        reusing = true;
        var counts = runSeeds(200) + " madeAgain " + madeAgain + " overtaken " + overtaken + " forALaterLife "
                     + forALaterLife + " closings " + closings + " liveRestores " + liveRestores;
        System.out.println("REUSE " + counts);
        // A tombstone outlives every removal that could still count, so none is left for a later life.
        assertEquals(0, forALaterLife, counts);
        assertTrue(madeAgain > 30 && closings > 0 && liveRestores > 0, counts);
    }

    @Test
    void creatingAndForgettingThroughTheNodesOwnPathIsNeverRefusedInTheSchedulesSearched() {
        minting = true;
        var counts = runSeeds(200) + " afterForgetting " + afterForgetting + " closings " + closings + " liveRestores "
                     + liveRestores;
        System.out.println("MINTED " + counts + " saves " + saves);
        // The minters share the world's one seeded source, so that they differ is given here, not tested. What can fail
        // a seed is a node's own path: create() refuses an identifier that the maps or the node hold already, and
        // forget() an entity that the maps or the outbox still show in the world.
        assertTrue(afterForgetting > 30 && restarts > 60 && checkpoints > 0 && closings > 0 && liveRestores > 0
                   && duplicates == 0, counts);
        assertSaved("onTheirWay", "leaving");
    }

    @Test
    void regionsThatChangeHandsWithBackupsKeepTheInvariantsInTheSchedulesSearched() {
        minting = true;
        regions = true;
        var counts = runSeeds(200) + " given " + given + " evictions " + evictions + " restored " + restored
                     + " closings " + closings + " liveRestores " + liveRestores;
        System.out.println("REGIONS " + counts + " saves " + saves);
        assertTrue(moves > 300 && given > 100 && evictions > 20 && restored > 50 && closings > 0 && liveRestores > 0,
                   counts);
        assertSaved("onTheirWay", "leaving", "regionsOnTheirWay", "neededNoPart");
    }
}
