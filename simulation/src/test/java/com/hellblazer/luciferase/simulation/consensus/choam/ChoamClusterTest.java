/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.memberships.comm.Gossiper;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperClient;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperServer;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperService;
import com.hellblazer.delos.ethereal.proto.ContextUpdate;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cluster that phase 1 of RDR-025 measures: CHOAM nodes on real Fireflies views.
 *
 * @author hal.hildebrand
 */
class ChoamClusterTest {

    private static final String PARKED_IN = "com.hellblazer.delos.utils.Utils.waitForCondition";

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void fourNodesDrivenByFirefliesViewsKeepOneLog(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            var ids = new ArrayList<Long>();
            for (long id = 0; id < 20; id++) {
                ids.add(id);
            }

            assertTrue(cluster.submitUntilApplied(cluster.nodes(), cluster.nodes(), ids, WAIT),
                       "not applied: " + cluster.states());
            assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the ledgers differ: " + cluster.states());
            var view = cluster.node(0).applied().getLast().diadem();
            var members = cluster.nodes().stream().map(n -> n.member().getId()).collect(Collectors.toSet());
            for (var node : cluster.nodes()) {
                assertEquals(view, node.applied().getLast().diadem(), "every node's CHOAM was given the same view");
                assertEquals(members, ChoamCluster.members(node.applied().getLast().context()));
            }
        }
    }

    /**
     * All founders have to be there until each of their joins is fixed (Delos ADR-0020), so a group one of whose four
     * founders never starts has no genesis block, although the three that run are a quorum of them. The cluster above,
     * with all four, is active in a few seconds.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aGroupWithAFounderThatNeverStartsIsNotFormed(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).absentFounder().build()) {
            cluster.startViews();
            var founders = cluster.founding().founders();
            var here = cluster.nodes().stream().map(n -> n.member().getId()).filter(founders::contains).count();
            assertEquals(4, founders.size(), "the founders");
            assertEquals(3, here, "the founders that are members");

            cluster.startChoam();

            assertFalse(Utils.waitForCondition(15_000, 100, () -> cluster.nodes().stream().anyMatch(n -> n.choam()
                                                                                                        .active())),
                        "a node became active: " + cluster.states());
            for (var node : cluster.nodes()) {
                assertEquals(-1, RejoinScenario.height(node), "a block was accepted: " + cluster.states());
            }
        }
    }

    /**
     * Bias 2, the default of Delos's contexts and of {@code TestClusterBuilder}, gives four members a committee of three.
     * A founding takes 3f + 1 or 3f + 2 founders, so the committee's three are refused. With all four named, the group
     * is formed and decides under the founders, and the view after theirs is not assembled: assembly is tried and finds
     * no majority. The clusters above, on bias 3, go from view to view.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void fourMembersOnBiasTwoNeedFourFoundersAndAssembleNoViewAfterTheirs(@WorkDirectory Path dir) throws Exception {
        var refused = assertThrows(IllegalArgumentException.class,
                                   () -> ChoamCluster.builder(dir.resolve("three")).bias(2).build());
        assertTrue(refused.getMessage().contains("3f + 1"), refused.getMessage());

        try (var assembly = new LogWatch("com.hellblazer.delos.choam.ViewAssembly");
             var cluster = ChoamCluster.builder(dir.resolve("four"))
                                       .bias(2)
                                       .founders(4)
                                       .settings(ChoamSettings.standard().withEpochs(15, 6))
                                       .start()) {
            var context = cluster.node(0).view().getContext();
            assertEquals(3, context.bftSubset(context.getId()).size(), "the committee of a view");
            var view = cluster.node(0).choam().getViewId();
            assertTrue(cluster.submitUntilApplied(cluster.nodes(), cluster.nodes(), List.of(1L), WAIT),
                       cluster.states());

            // each of the four says so once in a round of assembly: two rounds' worth
            assertTrue(Utils.waitForCondition(20_000, 100, () -> assembly.containing("No majority views").size() >= 8),
                       "the next view was not tried: " + cluster.states());

            assertTrue(cluster.submitUntilApplied(cluster.nodes(), cluster.nodes(), List.of(2L), WAIT),
                       "the founders' view decides no longer: " + cluster.states());
            assertEquals(view, cluster.node(0).choam().getViewId(), "a later view began: " + cluster.states());
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRebuiltFromItsFilesKeepsItsIdentity(@WorkDirectory Path dir) throws Exception {
        var files = dir.resolve("identity");
        final var created = DiskIdentity.create(files, ChoamCluster.entropy(121));
        var id = created.member().getId();
        var signature = created.member().sign("before");
        created.close();

        try (var loaded = DiskIdentity.load(files, ChoamCluster.entropy(122))) {
            assertEquals(id, loaded.member().getId(), "the digest");
            assertTrue(loaded.member().verify(signature, "before"), "a signature made before the reload");
            var signedAfter = loaded.member().sign("after");
            assertTrue(loaded.member().verify(signedAfter, "after"), "a signature made after the reload");

            // and it is a member that CHOAM can run with
            try (var cluster = ChoamCluster.builder(dir).diskMember(loaded).start()) {
                var disk = cluster.nodes().stream().filter(n -> n.member().getId().equals(id)).findFirst().orElseThrow();
                assertTrue(cluster.submitUntilApplied(List.of(disk), cluster.nodes(), List.of(1L), WAIT),
                           cluster.states());
            }
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void closeReturnsOnlyWhenEveryDelosThreadHasEndedAndNothingReachesAClosedKerl(@WorkDirectory Path dir)
    throws Exception {
        var files = dir.resolve("identity");
        DiskIdentity.create(files, ChoamCluster.entropy(123)).close();
        var disk = DiskIdentity.load(files, ChoamCluster.entropy(124));
        var before = ClusterThreads.mark();
        List<Thread> alive;
        var callsBefore = disk.calls();
        try (disk; var cluster = ChoamCluster.builder(dir).diskMember(disk).start()) {
            assertTrue(disk.calls() > callsBefore, "the cluster calls this KERL, so a late call could reach it");
            assertTrue(cluster.submitUntilApplied(cluster.running(), cluster.nodes(), List.of(1L), WAIT),
                       cluster.states());
            assertFalse(ClusterThreads.startedSince(before).isEmpty(), "a running cluster has threads to be seen");
            cluster.close();
            alive = ClusterThreads.startedSince(before);
        }
        // the KERL is closed now. With close() doing its job nothing is left and this does not wait; a thread left behind
        // is given the time to reach the closed KERL
        Utils.waitForCondition(10_000, 20, () -> ClusterThreads.startedSince(before).isEmpty());
        var late = disk.usesAfterClose();
        assertAll(() -> assertEquals(List.of(), alive, "threads alive after close()"),
                  () -> assertEquals(List.of(), late, "calls on the closed KERL"));

        // and a call on the closed KERL is one that is seen
        try {
            disk.kerl().getKeyEvent(disk.member().getIdentifier().getCoordinates());
        } catch (RuntimeException refused) {
            // the database is shut down
        }
        assertEquals(1, disk.usesAfterClose().size(), "a call after close is recorded");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void oneSeedMakesOneIdentity(@WorkDirectory Path dir) {
        try (var first = DiskIdentity.create(dir.resolve("first"), ChoamCluster.entropy(125));
             var again = DiskIdentity.create(dir.resolve("again"), ChoamCluster.entropy(125));
             var other = DiskIdentity.create(dir.resolve("other"), ChoamCluster.entropy(126))) {
            assertEquals(first.member().getId(), again.member().getId(), "one seed");
            assertNotEquals(first.member().getId(), other.member().getId(), "two seeds");
        }
    }

    /** Delos runs much of its work on executors, whose virtual threads are listed in containers of their own. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theHarnessSeesAVirtualThreadHoweverItWasStarted() throws Exception {
        var mark = ClusterThreads.mark();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(2);
        var waiting = ConcurrentHashMap.<Thread>newKeySet();
        Runnable wait = () -> {
            waiting.add(Thread.currentThread());
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.execute(wait);
            var alone = Thread.ofVirtual().start(wait);
            assertTrue(started.await(10, TimeUnit.SECONDS), "the threads did not start");
            var seen = ClusterThreads.startedSince(mark);
            release.countDown();
            alone.join();

            assertEquals(2, waiting.size());
            assertTrue(seen.containsAll(waiting), "started " + waiting + ", seen " + seen);
        }
    }

    /** Close waits for these, then reports them: a thread of Delos's can still write to a block store it closes. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aCloseNamesAVirtualThreadStillInDelosCode(@WorkDirectory Path dir) throws Exception {
        var release = new CountDownLatch(1);
        var cluster = ChoamCluster.builder(dir).build();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.execute(() -> parkInDelos(release));
            // as new as the other and alive as long, but not in Delos's code: not to be reported
            var bystander = Thread.ofVirtual().name("not-in-delos").start(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                var failure = assertThrows(IllegalStateException.class, cluster::close);

                assertTrue(failure.getMessage().contains(PARKED_IN), failure.getMessage());
                assertFalse(failure.getMessage().contains(bystander.getName()), failure.getMessage());
            } finally {
                release.countDown();
                bystander.join();
            }
        } finally {
            cluster.closeBlockStores();
        }
    }

    /**
     * Delos also runs on platform threads: the common pool's, gRPC's, its gossip scheduler's. A pool's threads are older
     * than the cluster when an earlier cluster of the same JVM used them, as this one is.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aCloseNamesAPlatformThreadInDelosCodeThoughItIsOlderThanTheCluster(@WorkDirectory Path dir) throws Exception {
        var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "older-than-the-cluster"))) {
            var older = pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            var cluster = ChoamCluster.builder(dir).build();
            pool.execute(() -> parkInDelos(release));
            awaitParkedInDelos(older);
            try {
                var failure = assertThrows(IllegalStateException.class, cluster::close);

                assertTrue(failure.getMessage().contains("\"older-than-the-cluster\" " ), failure.getMessage());
                assertTrue(failure.getMessage().contains(PARKED_IN), failure.getMessage());
            } finally {
                release.countDown();
                cluster.closeBlockStores();
            }
        }
    }

    /**
     * Another cluster's leftovers, or another test's, are not this one's to wait for: a virtual thread older than the
     * cluster, and a platform thread that was in Delos's code when the cluster was built.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void threadsInDelosCodeSinceBeforeTheClusterAreNotWaitedFor(@WorkDirectory Path dir) throws Exception {
        var release = new CountDownLatch(1);
        var virtual = Thread.ofVirtual().name("left-over-virtual").start(() -> parkInDelos(release));
        var platform = Thread.ofPlatform().name("left-over-platform").start(() -> parkInDelos(release));
        try {
            awaitParkedInDelos(virtual);
            awaitParkedInDelos(platform);
            var cluster = ChoamCluster.builder(dir).build();

            cluster.close();

            assertTrue(virtual.isAlive() && platform.isAlive(), "they were still there when the cluster closed");
        } finally {
            release.countDown();
            virtual.join();
            platform.join();
        }
    }

    private static void awaitParkedInDelos(Thread thread) {
        assertTrue(Utils.waitForCondition(10_000, 5, () -> Arrays.stream(thread.getStackTrace())
                                                                 .anyMatch(f -> f.toString().contains(PARKED_IN))),
                   thread.getName() + " did not get into Delos code");
    }

    /** A Delos method that waits, to stand for Delos work that has not ended. */
    private static void parkInDelos(CountDownLatch release) {
        Utils.waitForCondition(60_000, 10, () -> release.getCount() == 0);
    }

    /** The router factories a cluster is built with. */
    enum Routers {
        DEFAULT, PARTITIONABLE, LOOPBACK
    }

    /**
     * A handler that throws {@code RejectedExecutionException} leaves its call open: Delos neither completes nor fails
     * it. The caller waits for the call's deadline, 10 s, which is as long as closing a cluster waits for its threads,
     * so closing has to end the call, whichever routers the cluster runs on.
     */
    @ParameterizedTest
    @EnumSource(Routers.class)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void closingAClusterEndsACallItsServerNeverAnswers(Routers kind, @WorkDirectory Path dir) throws Exception {
        var served = new CountDownLatch(1);
        var silent = new GossiperService() {
            @Override
            public Update gossip(Gossip request, Digest from) {
                served.countDown();
                throw new RejectedExecutionException("left unanswered");
            }

            @Override
            public EpochAnswer ordered(EpochAsked asked, Digest from) {
                return EpochAnswer.getDefaultInstance();
            }

            @Override
            public void update(ContextUpdate request, Digest from) {
            }
        };
        var context = DigestAlgorithm.DEFAULT.digest("a call that is never answered");
        var answer = new CompletableFuture<Status.Code>();
        var builder = ChoamCluster.builder(dir);
        if (kind == Routers.PARTITIONABLE) {
            builder.routers(new PartitionableRouters());
        } else if (kind == Routers.LOOPBACK) {
            builder.routers(new LoopbackGrpcRouters());
        }
        try (var cluster = builder.build()) {
            var links = new ArrayList<CommonCommunications<Gossiper, GossiperService>>();
            for (int i = 0; i < 2; i++) {
                var router = cluster.communications(i);
                var member = cluster.node(i).member();
                links.add(router.create(member, context, silent, "silent",
                                        r -> new GossiperServer(router.getClientIdentityProvider(), null, r),
                                        GossiperClient.getCreate(null), Gossiper.getLocalLoopback(member)));
            }
            var to = cluster.node(1).member();
            Thread.ofVirtual().start(() -> {
                try {
                    links.get(0).connect(to).gossip(Gossip.getDefaultInstance());
                    answer.complete(Status.Code.OK);
                } catch (Throwable t) {
                    answer.complete(Status.fromThrowable(t).getCode());
                }
            });
            assertTrue(served.await(10, TimeUnit.SECONDS), "the call did not reach the server");
        }

        assertEquals(Status.Code.UNAVAILABLE, answer.get(30, TimeUnit.SECONDS),
                     "DEADLINE_EXCEEDED: the call ran on to its deadline");
    }

    /**
     * A founder that never starts leaves no group, so the start fails; the wait for it is cut short. This shows that a
     * failed start closes what it started. It does not show that the close waits for threads: here they have ended by the
     * time the nodes are stopped. {@link #aClusterClosedOnAnInterruptedThreadWaitsForItsThreads} shows the wait.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aStartThatFailsClosesWhatItStartedAndRestoresTheUserHome(@WorkDirectory Path dir) {
        var home = System.getProperty("user.home");
        var before = ClusterThreads.mark();
        var builder = ChoamCluster.builder(dir).absentFounder().firstStart(Duration.ofSeconds(3));

        var failure = assertThrows(AssertionError.class, builder::start);

        var alive = ClusterThreads.startedSince(before);
        assertAll(() -> assertTrue(failure.getMessage().startsWith("CHOAM did not become active"), failure.toString()),
                  () -> assertEquals(List.of(), List.of(failure.getSuppressed()), "closing it failed"),
                  () -> assertEquals(List.of(), alive, "threads alive after the failed start"),
                  () -> assertEquals(home, System.getProperty("user.home")));
    }

    /** The third node cannot make its directory, after the views and two nodes are built. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aClusterThatCannotBeBuiltLeavesTheUserHomeAsItWas(@WorkDirectory Path dir) throws Exception {
        var home = System.getProperty("user.home");
        var before = ClusterThreads.mark();
        Files.writeString(dir.resolve("node-2-2"), "a file where a directory goes");

        assertThrows(UncheckedIOException.class, () -> ChoamCluster.builder(dir).build());

        var alive = ClusterThreads.startedSince(before);
        assertAll(() -> assertEquals(List.of(), alive, "threads alive after the failed build"),
                  () -> assertEquals(home, System.getProperty("user.home")));
    }

    /**
     * As after a test's timeout, which interrupts the thread that then closes the cluster. A Delos thread is held until
     * the close is waiting for the threads, so a close that does not wait leaves it running.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aClusterClosedOnAnInterruptedThreadWaitsForItsThreads(@WorkDirectory Path dir) throws Exception {
        var home = System.getProperty("user.home");
        var before = ClusterThreads.mark();
        var cluster = ChoamCluster.builder(dir).start();
        var release = new CountDownLatch(1);
        var held = Thread.ofVirtual().start(() -> parkInDelos(release));
        var closing = Thread.currentThread();
        // by the name of the method that waits: were it renamed, the thread would stay held and the test would fail
        var releaser = Thread.ofPlatform().start(() -> {
            if (Utils.waitForCondition(30_000, 1, () -> Arrays.stream(closing.getStackTrace())
                                                              .anyMatch(f -> f.getMethodName()
                                                                              .equals("awaitThreadsEnded")))) {
                release.countDown();
            }
        });
        boolean interrupted;
        try {
            try {
                Thread.currentThread().interrupt();
                cluster.close();
            } finally {
                interrupted = Thread.interrupted();
            }

            var alive = ClusterThreads.startedSince(before);
            assertTrue(interrupted, "the interrupt was lost");
            assertAll(() -> assertFalse(held.isAlive(), "the held thread is still running"),
                      () -> assertEquals(List.of(), alive, "threads alive after close()"),
                      () -> assertEquals(home, System.getProperty("user.home")));
        } finally {
            release.countDown();
            held.join();
            releaser.join();
        }
    }

    @Test
    void aBlockStoreThatCannotBeClosedIsAFailure() {
        var member = DigestAlgorithm.DEFAULT.getOrigin();

        var failure = assertThrows(IllegalStateException.class,
                                   () -> ChoamCluster.closeStore("not a block store", member));

        assertTrue(failure.getMessage().contains(member.toString()), failure.getMessage());
    }
}
