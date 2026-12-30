/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A five member cluster one of whose members, its identity in files, is away for a while and then starts CHOAM with an
 * empty block store and an empty ledger.
 *
 * @author hal.hildebrand
 */
final class RejoinScenario implements AutoCloseable {

    /** Which block the returning member synchronizes from. */
    enum Anchor {
        /** Whatever gossip delivers first. */
        NATURAL,
        /** The block after the latest checkpoint. */
        AFTER_CHECKPOINT,
        /** The latest checkpoint block itself, the oldest block gossip holds when it is delivered first. */
        ON_CHECKPOINT
    }

    static final int      MEMBERS = 5;
    static final Duration WAIT    = Duration.ofSeconds(20);

    private static final Logger log = LoggerFactory.getLogger(RejoinScenario.class);

    private final Path         identityFiles;
    private final ChoamCluster cluster;
    private final int          index;
    private final Digest       id;
    private       WatchedIdentity disk;
    private       WatchedIdentity reloaded;
    private       long         next = 1;
    private       long         checkpointAtStop;
    private       long         anchorHeight = -1;
    private       Long         endBy;
    private final long         made         = System.nanoTime();

    /** Every wait of this scenario from now on ends by then, in {@link System#nanoTime}. */
    void endBy(long nanoTime) {
        endBy = nanoTime;
    }

    /** How long the next wait may take: {@link #WAIT}, or what is left before {@link #endBy} if that is less. */
    Duration left() {
        if (endBy == null) {
            return WAIT;
        }
        var left = Duration.ofNanos(Math.max(0, endBy - System.nanoTime()));
        return left.compareTo(WAIT) < 0 ? left : WAIT;
    }

    /** Where the time goes, for the runs where only the log can be read: milliseconds since the scenario was made. */
    void phase(String done) {
        log.info("Rejoin scenario: {} after {} ms, CPU {} ms", done, (System.nanoTime() - made) / 1_000_000,
                 ProcessHandle.current().info().totalCpuDuration().map(Duration::toMillis).orElse(-1L));
    }

    private RejoinScenario(Path dir, ChoamSettings settings, Duration viewGossip) {
        identityFiles = dir.resolve("identity");
        disk = WatchedIdentity.create(identityFiles, ChoamCluster.entropy(101));
        try {
            id = disk.member().getId();
            cluster = ChoamCluster.builder(dir)
                                  .members(MEMBERS)
                                  .settings(settings)
                                  .viewGossip(viewGossip)
                                  .diskMember(disk)
                                  .build();
            index = cluster.nodeOf(id).index();
        } catch (Throwable failure) {
            ChoamCluster.closeAfter(disk, failure);
            throw failure;
        }
    }

    /**
     * All five run CHOAM; the member is stopped later with {@link #stopMember()}. On Delos 0.5.1 stopping a running
     * member could stop the whole group, when a view was being assembled with it; that has not been measured again.
     */
    static RejoinScenario running(Path dir, ChoamSettings settings) throws InterruptedException {
        return ChoamCluster.startOrClose(new RejoinScenario(dir, settings, ChoamCluster.DEFAULT_VIEWS), scenario -> {
            scenario.cluster.startViews();
            scenario.cluster.startChoam();
            scenario.cluster.requireActive(ChoamCluster.FIRST_START);
        });
    }

    /**
     * The member joins the view and leaves it before any CHOAM starts, so the other four form the group without it and it
     * has never held a consensus key. The measurements were made this way.
     */
    static RejoinScenario leftBeforeTheStart(Path dir, ChoamSettings settings) throws InterruptedException {
        return ChoamCluster.startOrClose(new RejoinScenario(dir, settings, ChoamCluster.DEFAULT_VIEWS), scenario -> {
            scenario.cluster.startViews();
            scenario.stopMember();
            scenario.cluster.startChoam();
            scenario.cluster.requireActive(ChoamCluster.FIRST_START);
        });
    }

    /**
     * The member never starts its view: the other four form the view and the group without it, and it joins both for the
     * first time when it is restarted. CHOAM sees what it sees in {@link #leftBeforeTheStart}, a member it has never had
     * a key from, and there is no removal to wait for. Its views gossip quickly, see {@link ChoamCluster#QUICK_VIEWS}.
     */
    static RejoinScenario absentFromTheStart(Path dir, ChoamSettings settings) throws InterruptedException {
        return ChoamCluster.startOrClose(new RejoinScenario(dir, settings, ChoamCluster.QUICK_VIEWS), scenario -> {
            scenario.phase("cluster built");
            scenario.leave();
            scenario.cluster.startViews();
            scenario.phase("views formed without the member");
            scenario.cluster.startChoam();
            scenario.cluster.requireActive(ChoamCluster.FIRST_START);
            scenario.phase("CHOAM active");
        });
    }

    ChoamCluster cluster() {
        return cluster;
    }

    /** The digest of the member that is away, as first created. */
    Digest id() {
        return id;
    }

    /** A node that is never stopped. */
    ChoamCluster.Node survivor() {
        return cluster.node((index + 1) % MEMBERS);
    }

    static long height(ChoamCluster.Node node) {
        var height = node.choam().currentHeight();
        return height == null ? -1 : height.longValue();
    }

    /** The height of the latest checkpoint block the survivor has accepted, 0 for the genesis block. */
    long checkpointHeight() {
        var checkpoint = survivor().choam().getCheckpointManager().currentCheckpoint();
        // before the first checkpoint CHOAM holds a placeholder block with no height
        return checkpoint == null || checkpoint.height() == null ? 0 : checkpoint.height().longValue();
    }

    /** Submit through the running nodes in turn and wait until all of them have applied everything; the ids. */
    List<Long> load(int count) {
        var running = cluster.running();
        var ids = new ArrayList<Long>();
        for (int i = 0; i < count; i++) {
            ids.add(next++);
        }
        if (!cluster.submitUntilApplied(running, running, ids, left())) {
            throw new AssertionError("The load was not applied: " + cluster.states());
        }
        return ids;
    }

    /** Stop the member and wait until the others have been told it left. */
    void stopMember() {
        checkpointAtStop = checkpointHeight();
        leave();
        if (!cluster.awaitViews(left())) {
            throw new AssertionError("The stopped member was not removed: " + cluster.states());
        }
    }

    /** Stop the member's node and let go of its identity, which it is loaded from again. */
    private void leave() {
        cluster.stop(index);
        disk.close();
        disk = null;
    }

    /** The survivor's latest checkpoint block when the member was stopped, and now. */
    String checkpoints() {
        return "checkpoint block at %d when it stopped, at %d when it started again".formatted(checkpointAtStop,
                                                                                             checkpointHeight());
    }

    /**
     * Load until the others have accepted a checkpoint block above this height. With nothing to decide there is no next
     * block, so no next checkpoint, however long one waits. A new transaction is asked for about every second:
     * {@link #load} would wait 3 s for one that a view change had dropped, after the checkpoint was there.
     */
    long awaitCheckpointAbove(long height) {
        var deadline = System.nanoTime() + left().toNanos();
        while (checkpointHeight() <= height) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("No checkpoint above " + height + ": " + cluster.states());
            }
            cluster.firstDecided(survivor(), Duration.ofSeconds(1));
        }
        return checkpointHeight();
    }

    /** Start the member from its files, with an empty block store, synchronizing from the chosen block. */
    ChoamCluster.Node restart(Anchor anchor) throws InterruptedException {
        phase("restart asked");
        reloaded = WatchedIdentity.load(identityFiles, ChoamCluster.entropy(102));
        var node = cluster.restart(index, reloaded.member(), n -> queue(n, anchor));
        phase("member started");
        return node;
    }

    private void queue(ChoamCluster.Node node, Anchor anchor) {
        if (anchor == Anchor.NATURAL) {
            return;
        }
        var at = checkpointHeight() + (anchor == Anchor.AFTER_CHECKPOINT ? 1 : 0);
        if (!Utils.waitForCondition((int) left().toMillis(), 5, () -> height(survivor()) >= at)) {
            throw new AssertionError("No block at " + at + ": " + cluster.states());
        }
        var block = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT,
                                             survivor().choam().getBlockStore().getCertifiedBlock(ULong.valueOf(at)));
        log.info("The others are at: {}; {}; anchor: {} at: {} previous checkpoint: {}", height(survivor()),
                 checkpoints(), block.block.getBodyCase(), at,
                 block.block.getHeader().getLastCheckpoint());
        if (!node.choam().blockChainState().addPending(block)) {
            throw new AssertionError("The anchor was not queued");
        }
        anchorHeight = at;
    }

    /** The height of the block queued as the returning member's anchor, -1 if none was. */
    long anchorHeight() {
        return anchorHeight;
    }

    @Override
    public void close() {
        cluster.close();
        if (disk != null) {
            disk.close();
        }
        if (reloaded != null) {
            reloaded.close();
        }
    }
}
