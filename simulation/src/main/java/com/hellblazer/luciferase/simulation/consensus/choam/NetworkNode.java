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
import java.util.Optional;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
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
 * contradicts. CHOAM's {@code Session} keeps what it knows of its transactions under {@code user.home}, so the launcher
 * of a process sets that for the node it runs.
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
        /** The node kept its store. */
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

    /** How long {@link #close()} waits for CHOAM's threads before it leaves the block store open. */
    private static final Duration CHOAM_ENDS = Duration.ofSeconds(20);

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
    private volatile Set<Digest>             applied = Set.of();
    private volatile View                    view;
    /** Of {@link #view}: replaced with it. */
    private volatile FirefliesMembershipView membership;
    private boolean                          closed; // guarded by this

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
        this.votes = directory.resolve("view.votes");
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
        executor.failed().whenComplete((done, e) -> {
            if (e != null) {
                failure.completeExceptionally(e);
            }
        });
    }

    private static void refuseContradiction(StartMode mode, Path directory) {
        var store = directory.resolve(BLOCKS);
        if (mode == StartMode.RESUME) {
            if (!Files.exists(store)) {
                throw new IllegalStateException("Told to RESUME, and there is no block store in " + directory);
            }
            return;
        }
        // a store is never one alone: the keys beside it are of the same member of the same group
        var kept = Stream.of(store, directory.resolve(BLOCKS + ".consensus")).filter(Files::exists).toList();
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

    /** A change is handed on only while its members are still those of the view. */
    private synchronized void feed(ViewChange change) {
        var members = GroupMember.members(change.context());
        if (members.equals(GroupMember.members(view.getContext()))) {
            choam.rotateViewKeys(change);
            applied = members;
            viewed.accept(members);
        }
    }

    /** {@link #startView(boolean)} with others that may be running. */
    public void startView() {
        startView(false);
    }

    /**
     * Start the view.
     *
     * @param othersStopped for a node that resumes: whether all others of the group are stopped too, so that the group
     *                      has to start again. The first node of the plan then starts the view, as in a new world, and
     *                      the others join it. A stopped node cannot tell, so the deployment says it
     * @throws IllegalStateException the node was not told to resume and the others are said to be stopped
     */
    public void startView(boolean othersStopped) {
        if (othersStopped && mode != StartMode.RESUME) {
            throw new IllegalStateException("Only a node that resumes is told that the others are stopped, not " + mode);
        }
        router.start();
        var starts = mode == StartMode.FORM || othersStopped;
        join(starts ? (index == 0 ? 0 : 1) : Long.MAX_VALUE);
    }

    /**
     * Start the current view, asking the first {@code asked} of the others. With none it starts the group's view.
     *
     * @return completes when the view has joined
     */
    private CompletableFuture<Void> join(long asked) {
        var seeds = plan.sites()
                        .stream()
                        .filter(site -> !site.id().equals(member.getId()))
                        .limit(asked)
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
     * A view that was voted out takes no more part. A new one joins as a node does that starts again. The view calls this;
     * a test calls it in its stead.
     */
    synchronized void comeBack() {
        if (closed) {
            return;
        }
        votedOuts.incrementAndGet();
        attemptToJoinAgain(1);
    }

    /** One of the attempts that {@link #rejoin} allows, with a new view. */
    private synchronized void attemptToJoinAgain(int attempt) {
        if (closed) {
            return;
        }
        try {
            membership.close();
            view.stop();
            adopt(newView());
            if (attempt == 1) {
                report();
            }
            var attempted = view;
            join(Long.MAX_VALUE).orTimeout(rejoin.within().toNanos(), TimeUnit.NANOSECONDS).whenComplete((done, e) -> {
                if (e != null) {
                    Thread.ofVirtual().start(() -> failedToJoin(attempted, attempt, e));
                }
            });
        } catch (Throwable e) {
            failedToJoin(view, attempt, e);
        }
    }

    private void report() {
        try {
            votedOut.run();
        } catch (RuntimeException e) {
            logger.error("The report that the node was voted out failed, on: {}", member.getId(), e);
        }
    }

    private synchronized void failedToJoin(View attempted, int attempt, Throwable cause) {
        if (closed || view != attempted) {
            return;
        }
        if (attempt < rejoin.attempts()) {
            logger.warn("Attempt {} to join again after being voted out failed, on: {}", attempt, member.getId(), cause);
            attemptToJoinAgain(attempt + 1);
            return;
        }
        // nothing else would hear of it, and the node would stay out
        logger.error("Could not join again after being voted out, on: {}", member.getId(), cause);
        failure.completeExceptionally(new IllegalStateException(
        "Could not join again after being voted out, in " + attempt + " attempts: " + cause, cause));
    }

    /**
     * Another service between the members, over the same connections, for what need not go through the
     * {@link OwnershipNode}. To be opened on every member before {@link #startView}.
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
        return membership.installedView();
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
     * after 20 seconds, since they may still write to it.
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
        synchronized (this) {
            membership.close();
            view.stop();
        }
        router.close(Duration.ZERO);
    }
}
