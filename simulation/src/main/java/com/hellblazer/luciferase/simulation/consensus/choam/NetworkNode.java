/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.MtlsServer;
import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.StandardEpProvider;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.comm.grpc.ClientContextSupplier;
import com.hellblazer.delos.comm.grpc.ServerContextSupplier;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.fireflies.MicrometerFireflyMetrics;
import com.hellblazer.delos.fireflies.Parameters;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.VoteFile;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.delos.fireflies.FirefliesMembershipView;
import org.joou.ULong;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Provider;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * One member of a group whose others are in other processes, on this machine or another: a Fireflies view and a CHOAM on
 * Delos's mutual TLS server. Each side of a connection shows a certificate that its Delos identity has signed, and both
 * are checked against the identities in the {@link GroupPlan}.
 * <p>
 * Everything it keeps is in one directory, so a process that is started again there is the same member with its blocks,
 * its consensus keys and what it has voted on. It may start again only after the others have left it out of their views.
 * The deployment tells it at each start which {@link StartMode} applies, and it refuses one that its directory
 * contradicts. After a stop of the whole group the deployment also says which node starts the view again
 * ({@link #startViewAfterFullStop}). CHOAM's {@code Session} keeps what it knows of its transactions under
 * {@code user.home}, so the launcher of a process sets that for the node it runs.
 * <p>
 * The others may also vote it out while it runs, when it has not answered them for a while. Its view takes no more part
 * then, and if they tell it ({@link View#votedOut()}), it stops that one and joins them with a new one, as often as its
 * {@link Rejoin} says. Its CHOAM keeps running. The {@link #installedView()} is that of the current view, and there is
 * none until the new one has installed one.
 *
 * @author hal.hildebrand
 */
public final class NetworkNode implements GroupMember, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(NetworkNode.class);

    /**
     * What the deployment tells a node at its start (RDR-025, "Start modes"). A node does not work it out from what it
     * finds, and refuses to start when it contradicts that.
     */
    public enum StartMode {
        /** The group does not exist. The node has no store. */
        FORM,
        /** The group runs, and the node has no store: it gets the log from the others. */
        JOIN,
        /** The node kept its store, the consensus keys beside it and its view votes. */
        RESUME
    }

    /** How often a node that was voted out tries to join again before it gives up, and how long each try may take. */
    public record Rejoin(int attempts, Duration within) {
        public static final Rejoin STANDARD = new Rejoin(3, Duration.ofSeconds(60));

        public Rejoin {
            Objects.requireNonNull(within, "within");
            if (attempts < 1 || within.isNegative() || within.isZero()) {
                throw new IllegalArgumentException("At least one attempt, with time for it: " + attempts + ", " + within);
            }
        }
    }

    /** The file of the block store, in the node's directory. The consensus keys are in a directory beside it. */
    public static final String BLOCKS = "blocks";

    /** The file of the node's view votes, in its directory. */
    private static final String VOTES = "view.votes";

    /** How long {@link #close()} waits for CHOAM's threads before it leaves the block store open. */
    private static final Duration CHOAM_ENDS = Duration.ofSeconds(20);

    /** How long {@link #close()} waits for the threads of the views before it goes on. */
    private static final Duration VIEW_ENDS = Duration.ofSeconds(20);

    /** What {@link #close()} waits for at most, for the threads of CHOAM and then for those of the views. */
    public static final Duration CLOSE_WAITS = CHOAM_ENDS.plus(VIEW_ENDS);

    /** A certificate is made at each start. It begins earlier, for a peer whose clock is behind. */
    private static final Duration CLOCKS_DIFFER = Duration.ofHours(1);
    private static final Duration VALID         = Duration.ofDays(365);

    private final GroupPlan                  plan;
    private final int                        index;
    private final ControlledIdentifierMember member;
    private final Router                     router;
    private final Path                       votes;
    private final Verifiers                  verifiers;
    private final Runnable                   votedOut;
    private final Clock                      clock;
    private final CHOAM                      choam;
    private final CompletableFuture<Void>    failure = new CompletableFuture<>();
    private final StartMode                  mode;
    private final Rejoin                     rejoin;
    private final AtomicInteger              votedOuts = new AtomicInteger();
    private final Consumer<Set<Digest>>      viewed;
    private final StateMail                  mail;
    /** What makes the views after the first. A test puts one that cannot in its place. */
    volatile Supplier<View>                  views   = this::newView;
    /** How long {@link #close()} waits for the threads of the views. A test puts a shorter time in its place. */
    volatile Duration                        viewEnds = VIEW_ENDS;
    private volatile Set<Digest>             applied = Set.of();
    private volatile View                    view;
    /** Of {@link #view}: replaced with it, and null from a vote against the node until the new view is there. */
    private volatile FirefliesMembershipView membership;
    /** The views that the node was voted out of; guarded by this, as are the two below. */
    private final List<View>                 left    = new ArrayList<>();
    /** The attempts to join again since the node was last in a view. */
    private int                              attempts;
    private boolean                          closed;

    /**
     * @param index     the member's in the plan
     * @param directory the node's own: it keeps its blocks and its votes there
     * @param bind      the address to listen on, or null for the one the others call
     * @param mode      what the deployment says of this start
     * @param rejoin    how the node tries to join again after it was voted out
     * @param executor  what the log is applied to
     * @param viewed    told of the members of each view that is handed to CHOAM
     * @param states    told of each state message that comes, with the node it is from
     * @param votedOut  told each time the others have voted this node out, before it joins them again
     * @param clock     dates the certificate that the node shows the others
     * @throws IllegalStateException the start mode contradicts what the directory holds; nothing is written then
     */
    public NetworkNode(GroupPlan plan, int index, ControlledIdentifierMember member, Path directory, String bind,
                       StartMode mode, Rejoin rejoin, ClusterExecutor executor, Consumer<Set<Digest>> viewed, BiConsumer<Digest, byte[]> states, Runnable votedOut, Clock clock) {
        this.plan = plan;
        this.index = index;
        this.viewed = viewed;
        this.mode = Objects.requireNonNull(mode, "mode");
        this.rejoin = Objects.requireNonNull(rejoin, "rejoin");
        this.member = member;
        var site = plan.sites().get(index);
        if (!member.getId().equals(site.id())) {
            throw new IllegalArgumentException("Member " + member.getId() + " is not node " + index + " of the plan");
        }
        refuseContradiction(mode, directory);
        this.votes = directory.resolve(VOTES);
        this.votedOut = votedOut;
        this.verifiers = Verifiers.from(plan.kerl());
        this.clock = clock;
        this.router = router(bind == null ? site.endpoint() : bind, new StereotomyValidator(verifiers));
        adopt(newView());
        var founding = GroupMember.founding(GroupMember.founders(plan.members(), BIAS), plan.choam(),
                                            plan.nonce());
        var params = GroupMember.parameters(founding, plan.choam())
                                .setMvBuilder(new MvStoreBuilder().setFileName(
                                directory.resolve(BLOCKS).toFile()));
        params.getProducer().ethereal().setSigner(member);
        this.choam = new CHOAM(params.build(GroupMember.runtime(executor)
                                                       .setMember(member)
                                                       .setCommunications(router)
                                                       .setOnFailure(failure)
                                                       .setContext(GroupMember.context(view.getContext().getId(),
                                                                                       BIAS,
                                                                                       plan.sites().size()))
                                                       .build()));
        this.mail = new StateMail(StateMail.STATES, router, member, view.getContext().getId(), states);
        // the log fails on CHOAM's thread, with its lock held: who is told is not to run there
        executor.failed().whenCompleteAsync((done, e) -> {
            if (e != null) {
                failure.completeExceptionally(e);
            }
        }, task -> Thread.ofVirtual().start(task));
    }

    private static void refuseContradiction(StartMode mode, Path directory) {
        var store = directory.resolve(BLOCKS);
        var keys = directory.resolve(BLOCKS + ".consensus");
        if (mode == StartMode.RESUME) {
            // a node that lost its votes can vote against what it voted before, and is not started again
            for (var needed : List.of(store, keys, directory.resolve(VOTES))) {
                if (!Files.exists(needed)) {
                    throw new IllegalStateException(
                    "Told to RESUME, and there is no " + needed.getFileName() + " in " + directory);
                }
            }
            return;
        }
        // a store is never one alone: the keys beside it are of the same member of the same group
        var kept = Stream.of(store, keys).filter(Files::exists).toList();
        if (!kept.isEmpty()) {
            throw new IllegalStateException(
            "Told to " + mode + ", and there is a store: " + kept + ". Resume it, or remove it first");
        }
    }

    private void adopt(View made) {
        view = made;
        membership = new FirefliesMembershipView(made);
    }

    private View newView() {
        var made = new View(DynamicContext.<Participant>newBuilder()
                                          .setBias(BIAS)
                                          .setpByz(P_BYZ)
                                          .setCardinality(plan.sites().size())
                                          .build(), member, plan.sites().get(index).endpoint(), EventValidation.NONE,
                            verifiers, router, Parameters.newBuilder().setMaxPending(20).setMaximumTxfr(5).build(),
                            router, DigestAlgorithm.DEFAULT,
                            new MicrometerFireflyMetrics(member.getId(), new SimpleMeterRegistry()),
                            // what this node has voted on, so that it goes on from there with its next view
                            new VoteFile(votes));
        made.register("choam", this::feed);
        return made;
    }

    private Router router(String bind, CertificateValidator validator) {
        var from = Instant.ofEpochMilli(clock.currentTimeMillis()).minus(CLOCKS_DIFFER);
        var certificate = member.getCertificateWithPrivateKey(from, VALID,
                                                              SignatureAlgorithm.DEFAULT);
        var endpoints = plan.sites().stream().collect(Collectors.toMap(GroupPlan.Site::id, GroupPlan.Site::endpoint));
        var provider = new StandardEpProvider(EndpointProvider.reify(bind), ClientAuth.REQUIRE, validator,
                                              to -> endpoints.get(to.getId()));
        return new MtlsServer(member, provider, to -> client(certificate), server(certificate)).router(
        ServerConnectionCache.newBuilder().setTarget(200));
    }

    private static ClientContextSupplier client(CertificateWithPrivateKey certificate) {
        return new ClientContextSupplier() {
            @Override
            public SslContext forClient(ClientAuth clientAuth, String alias, CertificateValidator validator,
                                        String tlsVersion) {
                return MtlsServer.forClient(clientAuth, alias, certificate.getX509Certificate(),
                                            certificate.getPrivateKey(), validator);
            }
        };
    }

    private static ServerContextSupplier server(CertificateWithPrivateKey certificate) {
        return new ServerContextSupplier() {
            @Override
            public SslContext forServer(ClientAuth clientAuth, String alias, CertificateValidator validator,
                                        Provider provider) {
                return MtlsServer.forServer(clientAuth, alias, certificate.getX509Certificate(),
                                            certificate.getPrivateKey(), validator);
            }

            @Override
            public Digest getMemberId(X509Certificate key) {
                return ((SelfAddressingIdentifier) Stereotomy.decode(key).orElseThrow().identifier()).getDigest();
            }
        };
    }

    /** A change is handed on only while its members are still those of the view, and the node is open. */
    synchronized void feed(ViewChange change) {
        if (closed) {
            return;
        }
        var members = GroupMember.members(change.context());
        if (members.equals(GroupMember.members(view.getContext()))) {
            choam.rotateViewKeys(change);
            applied = members;
            viewed.accept(members);
        }
    }

    /**
     * Start the view of a node whose group is new, or runs: the first node of the plan starts the view of a new group
     * and the others join it, and a node that joins or resumes asks all the others.
     */
    public void startView() {
        router.start();
        var first = plan.sites().getFirst().id();
        join(site -> mode != StartMode.FORM || index != 0 && site.id().equals(first));
    }

    /**
     * Start the view of a node whose group was stopped as a whole, and so has no view to join. One node starts it and
     * the others join that one. A stopped node cannot tell whether the others run, so the deployment says both that they
     * are stopped and which node starts the view, the same one to every node.
     *
     * @param starts the index in the plan of the node that starts the view. It kept its store
     * @throws IllegalStateException the node was told to form a new group, or it is the one that is to start the view and
     *                               was told to join, so that it has no store
     */
    public void startViewAfterFullStop(int starts) {
        var starter = plan.sites().get(starts).id();
        if (mode == StartMode.FORM) {
            throw new IllegalStateException("A node that forms a new group has no stopped one to start again");
        }
        if (mode == StartMode.JOIN && starts == index) {
            throw new IllegalStateException(
            "Node " + index + " was told to join, so it has no store: a node that kept its store starts the view");
        }
        router.start();
        join(site -> starts != index && site.id().equals(starter));
    }

    /**
     * Start the current view, asking those of the others that pass. With none it starts the group's view.
     *
     * @return completes when the view has joined
     */
    private CompletableFuture<Void> join(Predicate<GroupPlan.Site> asked) {
        var seeds = plan.sites()
                        .stream()
                        .filter(site -> !site.id().equals(member.getId()))
                        .filter(asked)
                        .map(site -> new Seed(site.identifier(), site.endpoint()))
                        .toList();
        var joined = new CompletableFuture<Void>();
        var joining = view;
        joining.votedOut().thenRun(() -> {
            if (view == joining) {
                comeBack();
            }
        });
        joining.start(() -> joined.complete(null), plan.viewGossip(), seeds);
        return joined;
    }

    /**
     * A view that was voted out takes no more part. A new one joins as a node does that starts again. The view calls
     * this.
     */
    synchronized void comeBack() {
        if (closed) {
            return;
        }
        votedOuts.incrementAndGet();
        var old = membership;
        membership = null; // there is no view now, and what the old one installed says nothing
        if (old != null) {
            old.close();
        }
        report();
        joinAgain(new IllegalStateException("voted out again before it was back in"));
    }

    /**
     * The next of the attempts that {@link #rejoin} allows, with a new view. With none left the node fails.
     *
     * @param why the last attempt failed, if there was one
     */
    private synchronized void joinAgain(Throwable why) {
        if (closed) {
            return;
        }
        if (attempts >= rejoin.attempts()) {
            // nothing else would hear of it, and the node would stay out
            logger.error("Could not join again after being voted out, on: {}", member.getId(), why);
            failure.completeExceptionally(new IllegalStateException(
            "Could not join again after being voted out, in " + attempts + " attempts: " + why, why));
            return;
        }
        if (attempts > 0) {
            logger.warn("Attempt {} to join again after being voted out failed, on: {}", attempts, member.getId(), why);
        }
        attempts++;
        try {
            view.stop();
            left.removeIf(NetworkNode::ended);
            left.add(view);
            adopt(views.get());
            var attempted = view;
            join(site -> true).orTimeout(rejoin.within().toNanos(), TimeUnit.NANOSECONDS)
                              .whenComplete((done, e) -> Thread.ofVirtual().start(() -> attemptEnded(attempted, e)));
        } catch (Throwable e) {
            joinAgain(e);
        }
    }

    /** Whether nothing of a stopped view is at work any more, so that {@link #close()} has nothing to wait for. */
    private static boolean ended(View view) {
        try {
            return view.awaitTermination(Duration.ZERO);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private synchronized void attemptEnded(View attempted, Throwable failed) {
        if (closed || view != attempted) {
            return;
        }
        if (failed == null) {
            attempts = 0;
        } else {
            joinAgain(failed);
        }
    }

    private void report() {
        try {
            votedOut.run();
        } catch (RuntimeException e) {
            logger.error("The report that the node was voted out failed, on: {}", member.getId(), e);
        }
    }

    /**
     * Another service between the members, over the same connections, for what need not go through the
     * {@link OwnershipNode}. To be opened on every member before {@link #startView} or
     * {@link #startViewAfterFullStop}.
     *
     * @param name     of the service, the same on all members
     * @param receiver told of each message that comes, with the member it is from; on a thread of the connection
     */
    public StateMail open(String name, BiConsumer<Digest, byte[]> receiver) {
        return new StateMail(name, router, member, view.getContext().getId(), receiver);
    }

    /** Send a state message, once, and do not wait for it. Nothing is sent to a node that is not in the view. */
    public void send(Digest target, byte[] message) {
        var to = view.getContext().getMember(target);
        if (to != null) {
            mail.send(to, message);
        }
    }

    /**
     * The view that the current Fireflies view has installed: its identifier and all its members, those that this node
     * cannot reach at the moment included. Null until the first, and after the node was voted out until the new view has
     * one. A new object for each.
     */
    public MembershipView.InstalledView<Member> installedView() {
        var current = membership;
        return current == null ? null : current.installedView();
    }

    /** How often the others have voted this node out. */
    public int votedOutCount() {
        return votedOuts.get();
    }

    /**
     * The height of the block that this node needs and that more members than can be faulty have dropped, if CHOAM has
     * found so. Only reported: what to do is the operator's (Delos, DISASTER_RECOVERY.md S-01).
     */
    public Optional<ULong> behindTheStores() {
        return choam.behindTheStores();
    }

    /** The exit status that CHOAM asked for when it halted this member, if it has. Only reported. */
    public OptionalInt halted() {
        return choam.halted();
    }

    public Digest id() {
        return member.getId();
    }

    /** The members of the last view that was handed to CHOAM; empty before the first. */
    public Set<Digest> members() {
        return applied;
    }

    /**
     * The committee that orders the log now, as this node has applied it. A member that could not be reached while the
     * committee was chosen has a seat without a key, and has no say until the next committee, also when it is back. With
     * more seats of that kind than the committee tolerates faulty members, counting those that die, nothing more is
     * decided until one of the dead comes back.
     *
     * @param height that of the block that began its term
     * @param seated those with a key
     * @param vacant those without
     */
    public record Seats(long height, Set<Digest> seated, Set<Digest> vacant) {
    }

    /** Empty before the node has the first block of the log. */
    public Optional<Seats> seats() {
        var began = choam.blockChainState().getView();
        if (began == null) {
            return Optional.empty();
        }
        var joins = began.block.hasGenesis() ? began.block.getGenesis().getInitialView().getJoinsList()
                                             : began.block.getReconfigure().getJoinsList();
        var keyed = joins.stream()
                         .map(join -> join.getMember().getVm())
                         .collect(Collectors.partitioningBy(ViewMember::hasConsensusKey, Collectors.mapping(
                         member -> Digest.from(member.getId()), Collectors.toUnmodifiableSet())));
        return Optional.of(new Seats(began.height().longValue(), keyed.get(true), keyed.get(false)));
    }

    /**
     * Completes if CHOAM reports that it has failed, if the log could not be applied or restored, or if the node could
     * not join again after being voted out. The process is then to exit.
     */
    public CompletableFuture<Void> failure() {
        return failure;
    }

    @Override
    public View view() {
        return view;
    }

    @Override
    public CHOAM choam() {
        return choam;
    }

    /**
     * Stops CHOAM and the view and closes the block store. The store is left open if CHOAM's threads are still at work
     * after 20 seconds, since they may still write to it. It returns when the threads of the views are done too, or after
     * another 20 seconds. A thread of a view reads the member's key event log. If one is still at work then, this says so
     * at ERROR, and the caller is not to shut that log down: it ends the process, which ends the thread with it. The
     * launchers never shut the log down, and end their processes after this.
     */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        try {
            if (!choam.close(CHOAM_ENDS)) {
                logger.warn("CHOAM's threads are still at work after {}: the block store is left open, on: {}",
                            CHOAM_ENDS, member.getId());
            }
        } catch (InterruptedException e) {
            logger.warn("Interrupted while CHOAM ends: the block store is left open, on: {}", member.getId());
            Thread.currentThread().interrupt();
        }
        List<View> views;
        synchronized (this) {
            if (membership != null) {
                membership.close();
            }
            view.stop();
            views = Stream.concat(left.stream(), Stream.of(view)).toList();
        }
        router.close(Duration.ZERO);
        try {
            var deadline = clock.nanoTime() + viewEnds.toNanos(); // one for all of them
            var atWork = false;
            for (var each : views) {
                atWork |= !each.awaitTermination(Duration.ofNanos(Math.max(0, deadline - clock.nanoTime())));
            }
            if (atWork) {
                logger.error("Threads of a view are still at work after {}: they read the member's key event log, which is "
                             + "not to be shut down under them; end the process instead, on: {}", viewEnds,
                             member.getId());
            }
        } catch (InterruptedException e) {
            logger.error("Interrupted while the threads of the views end: they may still read the member's key event log, "
                         + "which is not to be shut down under them, on: {}", member.getId());
            Thread.currentThread().interrupt();
        }
    }
}
