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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.security.Provider;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * One member of a group whose others are in other processes, on this machine or another: a Fireflies view and a CHOAM on
 * Delos's mutual TLS server. Each side of a connection shows a certificate that its Delos identity has signed, and both
 * are checked against the identities in the {@link GroupPlan}.
 * <p>
 * Everything it keeps is in one directory, so a process that is started again there is the same member with its blocks,
 * its consensus keys and what it has voted on. It may start again only after the others have left it out of their views.
 * <p>
 * The others may also vote it out while it runs, when it has not answered them for a while. Its view takes no more part
 * then, and if they tell it ({@link View#votedOut()}), it stops that one and joins them with a new one. Its CHOAM keeps
 * running.
 *
 * @author hal.hildebrand
 */
public final class NetworkNode implements GroupMember, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(NetworkNode.class);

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
    private final Consumer<Set<Digest>>      viewed;
    private final StateMail                  mail;
    private volatile Set<Digest>             applied = Set.of();
    private volatile View                    view;
    private boolean                          closed; // guarded by this

    /**
     * @param index     the member's in the plan
     * @param directory the node's own: it keeps its blocks and its votes there. The process's {@code user.home} is set to
     *                  it, so a process can have one such node only
     * @param bind      the address to listen on, or null for the one the others call
     * @param executor  what the log is applied to
     * @param viewed    told of the members of each view that is handed to CHOAM
     * @param states    told of each state message that comes, with the node it is from
     * @param votedOut  told each time the others have voted this node out, before it joins them again
     * @param clock     dates the certificate that the node shows the others
     */
    public NetworkNode(GroupPlan plan, int index, ControlledIdentifierMember member, Path directory, String bind,
                       ClusterExecutor executor, Consumer<Set<Digest>> viewed, BiConsumer<Digest, byte[]> states, Runnable votedOut, Clock clock) {
        this.plan = plan;
        this.index = index;
        this.viewed = viewed;
        // CHOAM's Session keeps what it knows of its transactions in the user's home
        System.setProperty("user.home", directory.toAbsolutePath().toString());
        this.member = member;
        var site = plan.sites().get(index);
        if (!member.getId().equals(site.id())) {
            throw new IllegalArgumentException("Member " + member.getId() + " is not node " + index + " of the plan");
        }
        this.votes = directory.resolve("view.votes");
        this.votedOut = votedOut;
        this.verifiers = Verifiers.from(plan.kerl());
        this.clock = clock;
        this.router = router(bind == null ? site.endpoint() : bind, new StereotomyValidator(verifiers));
        this.view = newView();
        var founding = GroupMember.founding(GroupMember.founders(plan.members(), BIAS), plan.choam(),
                                            plan.nonce());
        var params = GroupMember.parameters(founding, plan.choam())
                                .setMvBuilder(new MvStoreBuilder().setFileName(
                                directory.resolve("blocks").toFile()));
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

    /**
     * Start the view.
     *
     * @param again whether the group exists already. If not, the first node of the plan starts it and the others ask that
     *              one until it answers; if so, this node asks all others
     */
    public void startView(boolean again) {
        router.start();
        join(again);
    }

    private void join(boolean again) {
        var seeds = plan.sites()
                        .stream()
                        .filter(site -> !site.id().equals(member.getId()))
                        .limit(again ? Long.MAX_VALUE : index == 0 ? 0 : 1)
                        .map(site -> new Seed(site.identifier(), site.endpoint()))
                        .toList();
        view.votedOut().thenRun(this::comeBack);
        view.start(() -> {
        }, plan.viewGossip(), seeds);
    }

    /**
     * A view that was voted out takes no more part. A new one joins as a node does that starts again. The view calls this;
     * a test calls it to make it fail.
     */
    synchronized void comeBack() {
        if (closed) {
            return;
        }
        try {
            votedOut.run();
            view.stop();
            view = newView();
            join(true);
        } catch (Throwable e) {
            // nothing else would hear of it, and the node would stay out
            logger.error("Could not join again after being voted out, on: {}", member.getId(), e);
            failure.completeExceptionally(e);
        }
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

    /** Completes if CHOAM reports that it has failed, or if the node could not join again after being voted out. */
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

    /** Leaves the block store to the end of the process, since CHOAM does not say when it has written its last block. */
    @Override
    public void close() {
        choam.stop();
        synchronized (this) {
            closed = true;
            view.stop();
        }
        router.close(Duration.ZERO);
    }
}
