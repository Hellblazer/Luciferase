/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.simulation.integration.TestClusterBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * An in-process cluster of CHOAM nodes on the Fireflies views of {@link TestClusterBuilder}, so that real view changes
 * drive CHOAM (RDR-025 phase 1). Routers, keys and the block store are as in Delos's {@code TestCHOAM}: in-process
 * routers, in-memory keys and an in-memory block store.
 * <p>
 * Each node's view change listener hands CHOAM a change only while its members are still the members of the node's
 * view, because Fireflies delivers changes on their own threads and in no fixed order.
 * <p>
 * The contexts use bias 3, which gives four rings and so a committee of four with a majority of three. The builder's
 * own default of bias 2 gives three rings and a committee of three, below the four that genesis needs.
 *
 * @author hal.hildebrand
 */
final class ChoamCluster implements AutoCloseable {

    static final int    BIAS  = 3;
    static final double P_BYZ = 0.1;

    private static final Logger   log          = LoggerFactory.getLogger(ChoamCluster.class);
    private static final Duration FF_GOSSIP    = Duration.ofMillis(10);
    private static final Digest   GENESIS_VIEW = DigestAlgorithm.DEFAULT.getOrigin().prefix("phase-1".hashCode());

    /** One CHOAM node: a member, its Fireflies view, its CHOAM instance and its ledger. */
    final class Node {
        private final int                        index;
        private final ControlledIdentifierMember member;
        private final View                       view;
        private final LedgerExecutor             ledger;
        private final CHOAM                      choam;
        private final CompletableFuture<Void>    failure  = new CompletableFuture<>();
        private final List<ViewChange>           received = new CopyOnWriteArrayList<>();
        private final List<ViewChange>           applied  = new CopyOnWriteArrayList<>();
        private volatile boolean                 stopped;

        private Node(int index, ControlledIdentifierMember member, View view, boolean generateGenesis) {
            this.index = index;
            this.member = member;
            this.view = view;
            var directory = workDirectory.resolve("node-" + index + "-" + incarnation++);
            try {
                Files.createDirectories(directory);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.ledger = new LedgerExecutor(directory);
            this.choam = createChoam(member, generateGenesis);
            view.register("choam-" + member.getId(), this::feed);
        }

        private CHOAM createChoam(ControlledIdentifierMember member, boolean generateGenesis) {
            DynamicContext<Member> context = DynamicContext.<Member>newBuilder()
                                                           .setId(view.getContext().getId())
                                                           .setBias(BIAS)
                                                           .setpByz(P_BYZ)
                                                           .setCardinality(cardinality)
                                                           .build();
            var params = Parameters.newBuilder()
                                   .setGenerateGenesis(generateGenesis)
                                   .setGenesisViewId(GENESIS_VIEW)
                                   .setGossipDuration(settings.gossip())
                                   .setBootstrap(BootstrapParameters.newBuilder()
                                                                    .setGossipDuration(Duration.ofMillis(10))
                                                                    .setMaxSyncBlocks(1_000)
                                                                    .setMaxViewBlocks(1_000)
                                                                    .build())
                                   .setProducer(ProducerParameters.newBuilder()
                                                                  .setMaxBatchCount(15_000)
                                                                  .setMaxBatchByteSize(8 * 1024 * 1024)
                                                                  .setGossipDuration(settings.gossip())
                                                                  .setBatchInterval(settings.batch())
                                                                  .setEthereal(Config.newBuilder()
                                                                                     .setEpochLength(
                                                                                     settings.epochLength())
                                                                                     .setNumberOfEpochs(
                                                                                     settings.numberOfEpochs())
                                                                                     .setUnitTimeoutMillis(
                                                                                     settings.unitTimeout()
                                                                                             .toMillis()))
                                                                  .build())
                                   .setCheckpointBlockDelta(settings.checkpointDelta());
            params.getProducer().ethereal().setSigner(member);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(member)
                                                           .setCommunications(fireflies.communications(index))
                                                           .setProcessor(ledger)
                                                           .setRestorer(ledger.restorer())
                                                           .setCheckpointer(ledger.checkpointer())
                                                           .setOnFailure(failure)
                                                           .setContext(context)
                                                           .build()));
        }

        private void feed(ViewChange change) {
            received.add(change);
            if (!feedViews) {
                return;
            }
            // A view change carries no sequence number, and the view offers no public way to ask for its identifier.
            if (members(change.context()).equals(members(view.getContext()))) {
                choam.rotateViewKeys(change);
                applied.add(change);
            } else {
                log.info("Dropped the stale view change: {} on: {}", change.diadem(), member.getId());
            }
        }

        int index() {
            return index;
        }

        ControlledIdentifierMember member() {
            return member;
        }

        CHOAM choam() {
            return choam;
        }

        View view() {
            return view;
        }

        LedgerExecutor ledger() {
            return ledger;
        }

        /** Completes if CHOAM reports that it has failed. */
        CompletableFuture<Void> failure() {
            return failure;
        }

        /** Every view change Fireflies delivered to this node, in the order delivered. */
        List<ViewChange> received() {
            return received;
        }

        /** The view changes that were handed to CHOAM. */
        List<ViewChange> applied() {
            return applied;
        }

        boolean stopped() {
            return stopped;
        }

        /**
         * Submit a ledger transaction through this node. The future completes when this node applies it.
         */
        CompletableFuture<Long> submit(long id, int padding, Duration timeout) {
            try {
                return choam.getSession().submit(LedgerExecutor.message(id, padding), timeout);
            } catch (InvalidTransaction e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        private void stop() {
            stopped = true;
            choam.stop();
            fireflies.stopMember(index);
        }
    }

    private final Path                           workDirectory;
    private final ChoamSettings                  settings;
    private final int                            cardinality;
    private final boolean                        feedViews;
    private final TestClusterBuilder.TestCluster fireflies;
    private final List<Node>                     nodes = new ArrayList<>();
    private final String                         previousHome;
    private       int                            incarnation;

    private ChoamCluster(Path workDirectory, ChoamSettings settings, List<ControlledIdentifierMember> identities,
                         KERL.AppendKERL kerl, TestClusterBuilder.RouterFactory routers, boolean feedViews) {
        this.workDirectory = workDirectory;
        this.settings = settings;
        this.cardinality = identities.size();
        this.feedViews = feedViews;
        // CHOAM's Session creates a directory in the user's home
        this.previousHome = System.setProperty("user.home", workDirectory.toString());
        var builder = new TestClusterBuilder().identities(identities, kerl).bias(BIAS).pByz(P_BYZ);
        if (routers != null) {
            builder.routers(routers);
        }
        this.fireflies = builder.build();
        IntStream.range(0, cardinality)
                 .forEach(i -> nodes.add(new Node(i, fireflies.member(i), fireflies.getViews().get(i), true)));
    }

    /** Builds a cluster; the defaults give new in-memory identities, in-process routers and fed view changes. */
    static final class Builder {
        private final Path                             workDirectory;
        private       int                              members   = 4;
        private       ChoamSettings                    settings  = ChoamSettings.standard();
        private       DiskIdentity                     disk;
        private       TestClusterBuilder.RouterFactory routers;
        private       boolean                          feedViews = true;

        private Builder(Path workDirectory) {
            this.workDirectory = workDirectory;
        }

        Builder members(int members) {
            this.members = members;
            return this;
        }

        Builder settings(ChoamSettings settings) {
            this.settings = settings;
            return this;
        }

        /** One of the members is this identity, which lives in files. */
        Builder diskMember(DiskIdentity disk) {
            this.disk = disk;
            return this;
        }

        Builder routers(TestClusterBuilder.RouterFactory routers) {
            this.routers = routers;
            return this;
        }

        /** Register no view change listener; the test feeds CHOAM itself. */
        Builder withoutViewFeed() {
            this.feedViews = false;
            return this;
        }

        /** Build the cluster, starting nothing. */
        ChoamCluster build() {
            var entropy = entropy(6);
            var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
            var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
            var identities = new ArrayList<ControlledIdentifierMember>();
            if (disk != null) {
                // the views verify every member against one KERL, so the disk member's inception goes into it
                kerl.append(disk.kerl().getKeyEvent(disk.member().getIdentifier().getCoordinates()));
                identities.add(disk.member());
            }
            while (identities.size() < members) {
                identities.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            }
            var cluster = new ChoamCluster(workDirectory, settings, identities, kerl, routers, feedViews);
            cluster.spares = stereotomy;
            return cluster;
        }

        /** Build the cluster, start the views and CHOAM, and wait until every node is active. */
        ChoamCluster start() throws InterruptedException {
            var cluster = build();
            cluster.startViews();
            cluster.startChoam();
            cluster.requireActive(Duration.ofSeconds(30));
            return cluster;
        }
    }

    private StereotomyImpl spares;

    static Builder builder(Path workDirectory) {
        return new Builder(workDirectory);
    }

    private static SecureRandom entropy(int seed) {
        try {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { (byte) seed, 6, 6 });
            return entropy;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An identity that is not yet a member, in the same KERL as the others. */
    ControlledIdentifierMember newIdentity() {
        return new ControlledIdentifierMember(spares.newIdentifier());
    }

    /** Start the Fireflies views and wait until every node has been told of the full view. */
    void startViews() throws InterruptedException {
        fireflies.bootstrapAndStart(FF_GOSSIP, 30);
        require(awaitViews(Duration.ofSeconds(30)), "The nodes were not given the full view");
    }

    void startChoam() {
        nodes.forEach(n -> n.choam.start());
    }

    Node node(int index) {
        return nodes.get(index);
    }

    List<Node> nodes() {
        return List.copyOf(nodes);
    }

    /** The nodes that have not been stopped. */
    List<Node> running() {
        return nodes.stream().filter(n -> !n.stopped).toList();
    }

    TestClusterBuilder.TestCluster fireflies() {
        return fireflies;
    }

    /** Stop a node's CHOAM and its Fireflies view. */
    void stop(int index) {
        nodes.get(index).stop();
    }

    /**
     * Start a stopped node again with an empty block store and an empty ledger. The new node's view joins, its CHOAM is
     * given the first view, and then CHOAM starts.
     *
     * @param index           the stopped node
     * @param member          its identity, or a new one that takes its place
     * @param generateGenesis as a deployment would set it on a restart; true makes the node wait for a new genesis
     */
    Node restart(int index, ControlledIdentifierMember member, boolean generateGenesis) throws InterruptedException {
        var view = fireflies.replaceMember(index, member);
        var node = new Node(index, member, view, generateGenesis);
        nodes.set(index, node);
        fireflies.join(index, FF_GOSSIP);
        require(Utils.waitForCondition(30_000, 20, () -> !(feedViews ? node.applied : node.received).isEmpty()),
                "The restarted node was given no view");
        node.choam.start();
        return node;
    }

    /** The member identifiers of a context. */
    static Set<Digest> members(com.hellblazer.delos.context.Context<?> context) {
        return context.allMembers().map(m -> ((Member) m).getId()).collect(Collectors.toSet());
    }

    /**
     * Wait until the last view change each running node was told of, and handed to CHOAM if the cluster feeds them,
     * names exactly the running members.
     */
    boolean awaitViews(Duration timeout) {
        var expected = running().stream().map(n -> n.member.getId()).collect(Collectors.toSet());
        return Utils.waitForCondition((int) timeout.toMillis(), 20, () -> running().stream().allMatch(n -> {
            var changes = feedViews ? n.applied : n.received;
            return !changes.isEmpty() && members(changes.getLast().context()).equals(expected);
        }));
    }

    boolean awaitActive(Collection<Node> expected, Duration timeout) {
        return Utils.waitForCondition((int) timeout.toMillis(), 20,
                                      () -> expected.stream().allMatch(n -> n.choam.active()));
    }

    void requireActive(Duration timeout) {
        require(awaitActive(running(), timeout), "CHOAM did not become active: " + states());
    }

    /** Wait until each of the nodes has applied every one of the transactions. */
    boolean awaitApplied(Collection<Node> on, Collection<Long> ids, Duration timeout) {
        return Utils.waitForCondition((int) timeout.toMillis(), 10,
                                      () -> on.stream().allMatch(n -> ids.stream().allMatch(n.ledger::contains)));
    }

    /** Wait until the nodes have applied the same transactions in the same order. */
    boolean awaitSameState(Collection<Node> on, Duration timeout) {
        return Utils.waitForCondition((int) timeout.toMillis(), 20, () -> on.stream()
                                                                           .map(n -> n.ledger.chain() + "/"
                                                                           + n.ledger.distinct())
                                                                           .distinct()
                                                                           .count() == 1);
    }

    String states() {
        return nodes.stream()
                    .map(n -> "%n%s%s".formatted(n.stopped ? "(stopped) " : "", n.choam.logState()))
                    .reduce("", String::concat);
    }

    ChoamSettings settings() {
        return settings;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    @Override
    public void close() {
        nodes.forEach(n -> n.choam.stop());
        fireflies.close();
        if (previousHome != null) {
            System.setProperty("user.home", previousHome);
        }
    }
}
