/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.choam.support.MVBlockStore;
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

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * An in-process cluster of CHOAM nodes on the Fireflies views of {@link TestClusterBuilder}, so that real view changes
 * drive CHOAM (RDR-025 phase 1). Routers and keys are as in Delos's {@code TestCHOAM}: in-process routers and in-memory
 * identity keys.
 * <p>
 * Each member's block store is a file in a directory of its own, so that Delos keeps the member's consensus keys beside
 * it, in a second directory named after the store. The two are kept or removed together, never one alone (Delos 0.5.2):
 * {@link #restart} removes both, which is a node that joins with an empty block store (RDR-025, "Restart"), and
 * {@link #restartFromStores} keeps both. A measurement whose conditions were declared on an in-memory block store asks
 * for one with {@link Builder#inMemoryBlockStores()}; Delos then keeps the keys in memory too.
 * <p>
 * The founders of the group are named before it starts (Delos ADR-0020): {@link Founding} is worked out once, when the
 * cluster is set up, and every node is given that one. There are as many founders as a committee has seats, the first in
 * the order of the members' ids, so the first committee is the founders. A member past them, as the fifth of five, is no
 * founder and takes the genesis from them. The genesis block is empty, {@code Parameters}' default genesis data.
 * <p>
 * Each node's view change listener hands CHOAM a change only while its members are still the members of the node's
 * view, because Fireflies delivers changes on their own threads and in no fixed order.
 * <p>
 * {@link #close} closes the stores only after every node is stopped, every node's two schedulers have terminated and no
 * thread with a Delos frame that started since the cluster was built is left. Delos has no method that says so: neither
 * {@code View} nor {@code CHOAM} has a way to await its end, {@code View}'s scheduler is private and only shut down, not
 * awaited, and gossip and much else runs on virtual threads that nothing keeps a handle to. So the harness reaches the
 * scheduler by reflection and reads the threads from the JDK's thread dump.
 * <p>
 * A founder that never starts leaves the group unformed, as all founders have to be there until each of their joins is
 * fixed. Founders may start seconds apart (Delos 0.5.3; on 0.5.2 they could not, Delos-ohau). {@link Builder#build} does
 * all the setup of every member and {@link #startChoam} then starts them one right after another, and whatever starts a
 * new chain waits {@link #FIRST_START} for it. A first start that hangs fails the test, with the state of every node;
 * nothing here starts it again.
 * <p>
 * A factory that throws closes what it made ({@link #startOrClose}), so that a failed start leaves no thread behind and
 * {@code user.home} as it was.
 * <p>
 * The contexts use bias 3, which gives four rings and so a committee of four with a majority of three. A first view of
 * bias 3 needs at least four members, and every member has to use the same bias.
 *
 * @author hal.hildebrand
 */
final class ChoamCluster implements AutoCloseable {

    static final int    BIAS  = 3;
    static final double P_BYZ = 0.1;
    /**
     * How long a new chain may take to become active: a hang guard, not a performance bound. It is under the tests' 60 s
     * guards, so that a first start that hangs fails with the state of every node and not with the guard's interrupt.
     */
    static final Duration FIRST_START = Duration.ofSeconds(30);

    private static final Logger   log          = LoggerFactory.getLogger(ChoamCluster.class);
    /** The Fireflies gossip interval the measurements were made with. */
    static final         Duration DEFAULT_VIEWS = Duration.ofMillis(10);
    /**
     * A shorter Fireflies gossip interval, for a test that waits for a member to be removed or admitted and measures
     * nothing. Fireflies counts those waits in its own gossip rounds (200 after a member is shunned, 100 after a join,
     * in 0.5.2), so the same rounds pass in less time. A measurement keeps the default.
     */
    static final Duration QUICK_VIEWS = Duration.ofMillis(5);
    private static final Duration ENDS_WITHIN = Duration.ofSeconds(10);
    /** Tells the founding of these clusters from another one by the same members. */
    private static final Digest   NONCE       = DigestAlgorithm.DEFAULT.getOrigin().prefix("phase-1".hashCode());

    /** One CHOAM node: a member, its Fireflies view, its CHOAM instance and its ledger. */
    final class Node {
        private final int                        index;
        private final ControlledIdentifierMember member;
        private final View                       view;
        private final ClusterExecutor            executor;
        private final CHOAM                      choam;
        private final CompletableFuture<Void>    failure  = new CompletableFuture<>();
        private final List<ViewChange>           received = new CopyOnWriteArrayList<>();
        private final List<ViewChange>           applied  = new CopyOnWriteArrayList<>();
        private volatile boolean                 stopped;

        private Node(int index, ControlledIdentifierMember member, View view, boolean keepStores) {
            this.index = index;
            this.member = member;
            this.view = view;
            var directory = workDirectory.resolve("node-" + index + "-" + incarnation++);
            try {
                Files.createDirectories(directory);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.executor = executors.make(member.getId(), directory);
            this.choam = createChoam(member, keepStores);
            view.register("choam-" + member.getId(), this::feed);
        }

        private CHOAM createChoam(ControlledIdentifierMember member, boolean keepStores) {
            DynamicContext<Member> context = DynamicContext.<Member>newBuilder()
                                                           .setId(view.getContext().getId())
                                                           .setBias(bias)
                                                           .setpByz(P_BYZ)
                                                           .setCardinality(cardinality)
                                                           .build();
            var params = Parameters.newBuilder()
                                   .setFounding(founding)
                                   // a founder that keeps nothing would forget what it signed: allowed here, for the
                                   // measurements declared on an in-memory block store
                                   .setFoundWithoutStore(!blocksOnDisk)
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
            if (blocksOnDisk) {
                var blocks = keepStores ? keptBlockStore(member.getId()) : emptyStores(member.getId());
                params.setMvBuilder(new Parameters.MvStoreBuilder().setFileName(blocks));
            }
            params.getProducer().ethereal().setSigner(member);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(member)
                                                           .setCommunications(fireflies.communications(index))
                                                           .setProcessor(executor)
                                                           .setRestorer(executor.restorer())
                                                           .setCheckpointer(executor.checkpointer())
                                                           .setOnFailure(failure)
                                                           .setContext(context)
                                                           .build()));
        }

        /** Synchronized: a change may not be handed to CHOAM after a newer one that was checked while it waited. */
        private synchronized void feed(ViewChange change) {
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

        /** The ledger of a cluster built without {@link Builder#executors}. */
        LedgerExecutor ledger() {
            if (executor instanceof LedgerExecutor ledger) {
                return ledger;
            }
            throw new IllegalStateException("This cluster's nodes keep no ledger");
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

        /** The members of CHOAM's own context: those whose submissions this node accepts. */
        Set<Digest> choamMembers() {
            return members(choam.context());
        }

        /**
         * Submit a ledger transaction through this node. The future completes when this node applies it.
         */
        CompletableFuture<Long> submit(long id, int padding, Duration timeout) {
            submissions.merge(id, 1, Integer::sum);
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
    /** The founding of the group, worked out once and given to every member. */
    private final Founding                       founding;
    private final boolean                        feedViews;
    private final boolean                        blocksOnDisk;
    private final ClusterExecutor.Factory        executors;
    private       Duration                       viewGossip = DEFAULT_VIEWS;
    private final TestClusterBuilder.TestCluster fireflies;
    private final int                            bias;
    private final List<Node>                     nodes = new ArrayList<>();
    private final String                         previousHome;
    private final ClusterThreads.Mark            threadsBefore;
    /** The calls the routers' servers have not closed; closing the cluster ends them. */
    private final OpenServerCalls                openCalls = new OpenServerCalls();
    private       int                            incarnation;
    private final AtomicLong                     probes = new AtomicLong(1L << 40);
    private final Map<Long, Integer>             submissions = new ConcurrentHashMap<>();

    private ChoamCluster(Path workDirectory, ChoamSettings settings, List<ControlledIdentifierMember> identities,
                         KERL.AppendKERL kerl, ClusterRouters routers, boolean feedViews, int bias,
                         boolean blocksOnDisk, List<Digest> absent, Integer founderCount,
                         ClusterExecutor.Factory executors) {
        this.bias = bias;
        this.blocksOnDisk = blocksOnDisk;
        this.executors = executors;
        this.workDirectory = workDirectory;
        this.settings = settings;
        this.cardinality = identities.size();
        this.founding = founding(identities, absent, founderCount);
        this.feedViews = feedViews;
        // CHOAM's Session creates a directory in the user's home
        this.previousHome = System.setProperty("user.home", workDirectory.toString());
        try {
            this.threadsBefore = ClusterThreads.mark();
            var builder = new TestClusterBuilder().identities(identities, kerl).bias(bias).pByz(P_BYZ);
            var made = routers != null ? routers : ClusterRouters.local();
            builder.routers((prefix, member) -> made.router(prefix, member, openCalls));
            this.fireflies = builder.build();
        } catch (Throwable failure) {
            restoreHome();
            throw failure;
        }
        try {
            IntStream.range(0, cardinality)
                     .forEach(
                     i -> nodes.add(new Node(i, fireflies.member(i), fireflies.getViews().get(i), false)));
        } catch (Throwable failure) {
            closeAfter(this, failure);
            throw failure;
        }
    }

    /**
     * As many founders as a committee has seats, one for each ring of a context. The absent ones, which are no member of
     * the cluster, take the places of the last of them.
     */
    private Founding founding(List<ControlledIdentifierMember> identities, List<Digest> absent, Integer founderCount) {
        var seats = DynamicContext.<Member>newBuilder()
                                  .setBias(bias)
                                  .setpByz(P_BYZ)
                                  .setCardinality(cardinality)
                                  .build()
                                  .getRingCount();
        var founders = new ArrayList<>(identities.stream()
                                                 .map(ControlledIdentifierMember::getId)
                                                 .sorted()
                                                 .limit((founderCount == null ? seats : founderCount) - absent.size())
                                                 .toList());
        founders.addAll(absent);
        var genesisData = Founding.settings(DigestAlgorithm.DEFAULT, settings.checkpointDelta(), List.of());
        return new Founding(founders, genesisData, NONCE);
    }

    /** The founding every node was given. */
    Founding founding() {
        return founding;
    }

    /** What a factory does with the thing it made before it hands it out. */
    @FunctionalInterface
    interface Start<T> {
        void run(T made) throws InterruptedException;
    }

    /** Start what was made, and close it if that throws; a failure to close is suppressed in the failure to start. */
    static <T extends AutoCloseable> T startOrClose(T made, Start<T> start) throws InterruptedException {
        try {
            start.run(made);
        } catch (Throwable failure) {
            closeAfter(made, failure);
            throw failure;
        }
        return made;
    }

    static void closeAfter(AutoCloseable made, Throwable failure) {
        try {
            made.close();
        } catch (Throwable closing) {
            failure.addSuppressed(closing);
        }
    }

    /** Builds a cluster; the defaults give new in-memory identities, in-process routers and fed view changes. */
    static final class Builder {
        private final Path                             workDirectory;
        private       int                              members   = 4;
        private       ChoamSettings                    settings  = ChoamSettings.standard();
        private final List<DiskIdentity>               disks     = new ArrayList<>();
        private       ClusterRouters                   routers;
        private       boolean                          feedViews = true;
        private       int                              bias      = BIAS;
        private       boolean                          blocksOnDisk = true;
        private       boolean                          absentFounder;
        private       Integer                          founderCount;
        private       Duration                         firstStart = FIRST_START;
        private       ClusterExecutor.Factory          executors  = (member, directory) -> new LedgerExecutor(directory);
        private       Duration                         viewGossip = DEFAULT_VIEWS;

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

        /** One of the members is this identity, which lives in files. May be called for several members. */
        Builder diskMember(DiskIdentity disk) {
            disks.add(disk);
            return this;
        }

        Builder routers(ClusterRouters routers) {
            this.routers = routers;
            return this;
        }

        /** The bias of the views' contexts and of CHOAM's. */
        Builder bias(int bias) {
            this.bias = bias;
            return this;
        }

        /** Name this many of the members as founders, in place of as many as a committee has seats. */
        Builder founders(int founderCount) {
            this.founderCount = founderCount;
            return this;
        }

        /**
         * Name, in place of one member, a founder that never starts, so that the group is never formed. For a test of a
         * start that fails.
         */
        Builder absentFounder() {
            this.absentFounder = true;
            return this;
        }

        /** How long {@link #start} waits for the chain: shorter only for a test of a start that fails. */
        Builder firstStart(Duration firstStart) {
            this.firstStart = firstStart;
            return this;
        }

        /** The Fireflies gossip interval, see {@link ChoamCluster#QUICK_VIEWS}. */
        Builder viewGossip(Duration viewGossip) {
            this.viewGossip = viewGossip;
            return this;
        }

        /** What each node applies the log to, in place of a {@link LedgerExecutor}. */
        Builder executors(ClusterExecutor.Factory executors) {
            this.executors = executors;
            return this;
        }

        /** Keep each block store, and with it the consensus keys, in memory. */
        Builder inMemoryBlockStores() {
            this.blocksOnDisk = false;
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
            for (var disk : disks) {
                // the views verify every member against one KERL, so a disk member's inception goes into it
                kerl.append(disk.kerl().getKeyEvent(disk.member().getIdentifier().getCoordinates()));
                identities.add(disk.member());
            }
            while (identities.size() < members) {
                identities.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            }
            // its identifier is made in the KERL, and no node is ever started for it
            var absent = absentFounder ? List.of(new ControlledIdentifierMember(stereotomy.newIdentifier()).getId())
                                       : List.<Digest>of();
            var cluster = new ChoamCluster(workDirectory, settings, identities, kerl, routers, feedViews, bias,
                                           blocksOnDisk, absent, founderCount, executors);
            cluster.spares = stereotomy;
            cluster.viewGossip = viewGossip;
            return cluster;
        }

        /** Build the cluster, start the views and CHOAM, and wait until every node is active. */
        ChoamCluster start() throws InterruptedException {
            return startOrClose(build(), cluster -> {
                cluster.startViews();
                cluster.startChoam();
                cluster.requireActive(firstStart);
            });
        }
    }

    private StereotomyImpl spares;

    static Builder builder(Path workDirectory) {
        return new Builder(workDirectory);
    }

    /**
     * Start a group of four and close it. For a class whose methods count their waits from their own start: the first
     * method a test JVM runs otherwise pays for the warm-up of the JVM out of that time. On a CI runner the first group of
     * a JVM took 9 to 13 s to have CHOAM active, and the next ones 2 to 4 s.
     */
    static void warmUp() throws IOException, InterruptedException {
        var directory = Files.createTempDirectory("choam-warm-up-");
        try {
            builder(directory).start().close();
        } finally {
            WorkDirectory.Resolver.delete(directory);
        }
    }

    /** Seeded randomness: the same seed gives the same keys. */
    static SecureRandom entropy(int seed) {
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
        startViews(Duration.ofSeconds(30));
    }

    /** As {@link #startViews()}, with more time for a large cluster. */
    void startViews(Duration within) throws InterruptedException {
        fireflies.bootstrapAndStart(viewGossip, (int) within.toSeconds());
        require(awaitViews(within), "The nodes were not given the full view");
    }

    /** Start CHOAM on every node that has not been stopped. */
    void startChoam() {
        running().forEach(n -> n.choam.start());
    }


    Node node(int index) {
        return nodes.get(index);
    }

    /** The router the member at the index runs its view and CHOAM on. */
    Router communications(int index) {
        return fireflies.communications(index);
    }

    /** The node of the member with this digest. */
    Node nodeOf(Digest member) {
        return nodes.stream().filter(n -> n.member.getId().equals(member)).findFirst().orElseThrow();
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
     * Start a stopped node again with empty stores and an empty ledger. The new node's view joins, its CHOAM is given the
     * first view, and then CHOAM starts. It is given the founding, as every member is.
     *
     * @param index  the stopped node
     * @param member its identity, or a new one that takes its place
     */
    Node restart(int index, ControlledIdentifierMember member) throws InterruptedException {
        return restart(index, member, n -> {
        });
    }

    /**
     * As {@link #restart(int, ControlledIdentifierMember)}, running an action on the new node after it has joined the
     * view and before its CHOAM starts.
     */
    Node restart(int index, ControlledIdentifierMember member, Consumer<Node> beforeStart)
    throws InterruptedException {
        return start(rejoin(index, member), beforeStart);
    }

    /**
     * Start a stopped node again as the same member, keeping its block store and the consensus keys beside it. Its ledger
     * is new: CHOAM builds it again from the stored chain.
     */
    Node restartFromStores(int index, ControlledIdentifierMember member) throws InterruptedException {
        if (!blocksOnDisk || !Files.exists(blockStore(member.getId()))) {
            throw new IllegalStateException("No block store to restart from for: " + member.getId());
        }
        return start(rejoin(index, member, true), n -> {
        });
    }

    private Node start(Node node, Consumer<Node> beforeStart) {
        require(Utils.waitForCondition(30_000, 20, () -> !(feedViews ? node.applied : node.received).isEmpty()),
                "The restarted node was given no view");
        beforeStart.accept(node);
        node.choam.start();
        return node;
    }

    /**
     * Join the view again with a stopped node's place, with empty stores, without starting CHOAM and without waiting for
     * the join to succeed. Until {@code node.choam().start()} the member is in the view and its CHOAM answers nothing.
     */
    Node rejoin(int index, ControlledIdentifierMember member) throws InterruptedException {
        return rejoin(index, member, false);
    }

    private Node rejoin(int index, ControlledIdentifierMember member, boolean keepStores)
    throws InterruptedException {
        var stopped = nodes.get(index);
        require(stopped.stopped, "Only a stopped node can join again: " + stopped.member.getId());
        // its threads cannot be told from those of the running nodes, so only its schedulers can be waited for
        var running = awaitSchedulers(stopped, System.nanoTime() + ENDS_WITHIN.toNanos());
        require(running.isEmpty(), "Not terminated " + ENDS_WITHIN + " after the node was stopped: " + running);
        closeBlockStore(stopped);
        var view = fireflies.replaceMember(index, member);
        var node = new Node(index, member, view, keepStores);
        nodes.set(index, node);
        fireflies.join(index, viewGossip);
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
        return awaitViews(running(), timeout);
    }

    /** As {@link #awaitViews(Duration)}, for the nodes on one side of a split: their views name them and no other. */
    boolean awaitViews(Collection<Node> on, Duration timeout) {
        var expected = on.stream().map(n -> n.member.getId()).collect(Collectors.toSet());
        return Utils.waitForCondition((int) timeout.toMillis(), 20, () -> on.stream().allMatch(n -> {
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
                                      () -> on.stream().allMatch(n -> ids.stream().allMatch(n.ledger()::contains)));
    }

    /** Wait until the nodes have applied the same transactions in the same order. */
    boolean awaitSameState(Collection<Node> on, Duration timeout) {
        return Utils.waitForCondition((int) timeout.toMillis(), 20, () -> on.stream()
                                                                           .map(n -> n.ledger().chain() + "/"
                                                                           + n.ledger().distinct())
                                                                           .distinct()
                                                                           .count() == 1);
    }

    /**
     * Submit transactions and wait until every observer has applied all of them, submitting the missing ones again
     * every few seconds. One submission is not enough to rely on: CHOAM drops some at the end of a view. A transaction
     * may therefore be applied more than once.
     */
    boolean submitUntilApplied(List<Node> through, Collection<Node> observers, List<Long> ids, Duration within) {
        var deadline = System.nanoTime() + within.toNanos();
        var next = 0;
        while (System.nanoTime() < deadline) {
            var missing = ids.stream()
                             .filter(id -> !observers.stream().allMatch(n -> n.ledger().contains(id)))
                             .toList();
            if (missing.isEmpty()) {
                return true;
            }
            for (var id : missing) {
                through.get(next++ % through.size()).submit(id, 64, within);
            }
            awaitApplied(observers, missing, Duration.ofSeconds(3));
        }
        return false;
    }

    /**
     * Submit through one node, a new transaction about every second, until it has applied one of them. For asking
     * whether the group still decides, and whether a node's submissions are taken.
     *
     * @return the first of them it applied, or -1 if it applied none within the time
     */
    long firstDecided(Node via, Duration within) {
        var deadline = System.nanoTime() + within.toNanos();
        var asked = new ArrayList<Long>();
        var first = new AtomicLong(-1);
        while (first.get() < 0 && System.nanoTime() < deadline) {
            var txn = probes.getAndIncrement();
            var future = via.submit(txn, 64, within);
            asked.add(txn);
            Utils.waitForCondition(1_000, 10, () -> {
                asked.stream().filter(via.ledger()::contains).findFirst().ifPresent(first::set);
                return first.get() >= 0;
            });
            if (future.state() == Future.State.FAILED) {
                log.debug("Not applied: {} through: {}", future.exceptionNow(), via.member.getId());
            }
        }
        log.info("Asked through: {} times: {} decided: {}", via.member.getId(), asked.size(), first.get() >= 0);
        return first.get();
    }

    /** How often this transaction has been submitted, through any node. CHOAM applies each submission at most once. */
    int submissions(long id) {
        return submissions.getOrDefault(id, 0);
    }

    String states() {
        return nodes.stream()
                    .map(n -> "%n%s%s".formatted(n.stopped ? "(stopped) " : "", n.choam.logState()))
                    .reduce("", String::concat);
    }

    ChoamSettings settings() {
        return settings;
    }

    /**
     * Where Delos keeps this member's consensus keys and the log of what it signed with them: beside its block store,
     * in a directory named after it.
     */
    Path consensusDirectory(Digest member) {
        var blocks = blockStore(member);
        return blocks.resolveSibling(blocks.getFileName() + ".consensus");
    }

    /** The file of this member's block store. One place per member, for as long as the cluster lives. */
    private Path blockStore(Digest member) {
        return workDirectory.resolve("members").resolve(HexFormat.of().formatHex(member.getBytes())).resolve("blocks");
    }

    private File keptBlockStore(Digest member) {
        return blockStore(member).toFile();
    }

    /** A new place for this member's block store: the store and the consensus directory beside it, both removed. */
    private File emptyStores(Digest member) {
        var blocks = blockStore(member);
        try {
            Files.createDirectories(blocks.getParent());
            Files.deleteIfExists(blocks);
            var keys = consensusDirectory(member);
            if (Files.exists(keys)) {
                try (var paths = Files.walk(keys)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(path);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return blocks.toFile();
    }

    /** Close a stopped node's block store. CHOAM does not, and a store in a file holds the file and a writer thread. */
    private void closeBlockStore(Node node) {
        if (blocksOnDisk) {
            closeStore(node.choam.getBlockStore(), node.member.getId());
        }
    }

    /**
     * Close the store under a CHOAM block store. CHOAM gives no way to it, so this goes through {@code MVBlockStore}'s
     * map of blocks.
     *
     * @throws IllegalStateException if it cannot be reached or closed, as on a Delos that changes that field
     */
    static void closeStore(Object blockStore, Digest member) {
        try {
            var field = MVBlockStore.class.getDeclaredField("blocks");
            field.setAccessible(true);
            var blocks = field.get(blockStore);
            ((AutoCloseable) blocks.getClass().getMethod("getStore").invoke(blocks)).close();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot close the block store of: " + member, e);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private boolean closed;

    /**
     * Stop every node, wait until what the cluster runs has ended, and only then close the block stores. A member's
     * identity on disk is closed only after this. An interrupt that is pending, as after a test's timeout, does not cut
     * the waiting short; it is pending again on return.
     *
     * @throws IllegalStateException naming the schedulers and threads that are still running after ten seconds, with
     *                               the threads' whole stacks, the block stores then being left open; or naming a block
     *                               store that cannot be closed
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        var interrupted = Thread.interrupted();
        try {
            nodes.forEach(n -> n.choam.stop());
            fireflies.close();
            // a router closes gracefully, which lets a call that no server answers run to its deadline
            var ended = openCalls.end();
            var deadline = System.nanoTime() + ENDS_WITHIN.toNanos();
            var running = new ArrayList<String>();
            nodes.forEach(n -> running.addAll(awaitSchedulers(n, deadline)));
            running.addAll(awaitThreadsEnded(deadline));
            if (!running.isEmpty()) {
                var message = "Still running %s after every node was stopped, block stores left open; server calls "
                + "ended by the close: %s%n%s";
                throw new IllegalStateException(message.formatted(ENDS_WITHIN, ended,
                                                                  String.join(System.lineSeparator(), running)));
            }
            closeBlockStores();
        } finally {
            restoreHome();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Close every store that can be closed, then report those that cannot. {@link #close} does this; a test whose close
     * failed by design does it afterwards.
     */
    void closeBlockStores() {
        IllegalStateException failed = null;
        for (var node : nodes) {
            try {
                closeBlockStore(node);
            } catch (IllegalStateException e) {
                if (failed == null) {
                    failed = e;
                } else {
                    failed.addSuppressed(e);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    private void restoreHome() {
        if (previousHome != null) {
            System.setProperty("user.home", previousHome);
        }
    }

    /** Wait for a stopped node's CHOAM and View schedulers; the names of those not terminated by the deadline. */
    private List<String> awaitSchedulers(Node node, long deadline) {
        var running = new ArrayList<String>();
        if (!terminates(node.choam.getScheduler(), deadline)) {
            running.add("the CHOAM scheduler of " + node.member.getId());
        }
        if (!terminates(viewScheduler(node.view), deadline)) {
            running.add("the View scheduler of " + node.member.getId());
        }
        return running;
    }

    private static boolean terminates(ExecutorService scheduler, long deadline) {
        // stop() of a CHOAM or View that was never started leaves its scheduler open
        scheduler.shutdown();
        try {
            return scheduler.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return scheduler.isTerminated();
        }
    }

    private static ExecutorService viewScheduler(View view) {
        try {
            var field = View.class.getDeclaredField("scheduler");
            field.setAccessible(true);
            return (ExecutorService) field.get(view);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot reach the scheduler of a View", e);
        }
    }

    /**
     * Wait for the virtual threads made since the cluster was built to end, and for the platform threads to be out of
     * Delos's code, older ones than the cluster among them. A platform thread that was in Delos's code when the cluster
     * was built is left out, and a task queued for a pool and not yet on a thread is not seen (see
     * {@link ClusterThreads#startedSince}). The threads still in Delos's code when the wait is over are reported, with
     * their stacks.
     */
    private List<String> awaitThreadsEnded(long deadline) {
        var remaining = (int) Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        if (Utils.waitForCondition(remaining, 10, () -> ClusterThreads.startedSince(threadsBefore).isEmpty())) {
            return List.of();
        }
        var alive = ClusterThreads.startedSince(threadsBefore);
        var delos = ClusterThreads.delosAmong(alive);
        if (delos.isEmpty() && !alive.isEmpty()) {
            log.warn("{} threads made since the cluster was built are still alive, none of them in Delos's code: {}",
                     alive.size(), alive);
        }
        return delos.stream().map(ChoamCluster::report).toList();
    }

    private static String report(ClusterThreads.Live thread) {
        return "%s%s".formatted(thread, frames(thread.stack()));
    }

    private static String frames(List<String> stack) {
        return stack.stream().map(f -> System.lineSeparator() + "    " + f).collect(Collectors.joining());
    }
}
