/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.integration;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.MicrometerServerConnectionCacheMetrics;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.MicrometerFireflyMetrics;
import com.hellblazer.delos.fireflies.Parameters;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.VoteStore;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Builder for Fireflies test clusters using LocalServer (in-process routing).
 * <p>
 * Creates local Fireflies clusters for integration testing with:
 * - In-process communication via LocalServer (no network, no MTLS)
 * - Proper gateway router for view changes
 * - Automatic bootstrap and stabilization
 * - Clean shutdown via close() method
 * <p>
 * Based on Delos E2ETest.java pattern.
 * <p>
 * For the CHOAM cluster of RDR-025 phase 1 the builder also takes the identities and the KERL from the caller and the
 * routers from a {@link RouterFactory}, and a started cluster can stop one member and start it again.
 *
 * @author hal.hildebrand
 */
public class TestClusterBuilder {

    /** Equal on every member; a first view of bias 3 needs at least four of them. */
    private static final int    DEFAULT_BIAS  = 3;
    private static final double DEFAULT_P_BYZ = 0.1;

    /**
     * Makes the router of one member. Members that are to reach each other are made with the same prefix.
     */
    @FunctionalInterface
    public interface RouterFactory {
        Router router(String prefix, ControlledIdentifierMember member);
    }

    /** The in-process router of Delos's own tests. */
    public static RouterFactory localRouters(MeterRegistry registry) {
        return (prefix, member) -> new LocalServer(prefix, member).router(
        ServerConnectionCache.newBuilder()
                             .setTarget(200)
                             .setMetrics(new MicrometerServerConnectionCacheMetrics(registry)));
    }

    /** One member's view and the two routers it runs on. */
    private record Node(View view, Router communications, Router gateway) {
    }

    /**
     * Test cluster with Views, Routers, Members, and lifecycle management.
     */
    public static class TestCluster implements AutoCloseable {
        private final List<View>                               views;
        private final List<Router>                             communications;
        private final List<Router>                             gateways;
        private final Map<Digest, ControlledIdentifierMember>  members;
        private final KERL.AppendKERL                          kerl;
        private final int                                      cardinality;
        private final Function<ControlledIdentifierMember, Node> nodes;
        private final Set<Integer>                             stopped = new TreeSet<>();

        private TestCluster(List<Node> built,
                            Map<Digest, ControlledIdentifierMember> members,
                            KERL.AppendKERL kerl,
                            Function<ControlledIdentifierMember, Node> nodes) {
            this.views = new ArrayList<>(built.stream().map(Node::view).toList());
            this.communications = new ArrayList<>(built.stream().map(Node::communications).toList());
            this.gateways = new ArrayList<>(built.stream().map(Node::gateway).toList());
            this.members = members;
            this.kerl = kerl;
            this.cardinality = members.size();
            this.nodes = nodes;
        }

        /** The member at the index, in the order of {@link #getViews()}. */
        public ControlledIdentifierMember member(int index) {
            return getMember(index);
        }

        /** The router that the view at the index runs on; other services of the member can use it too. */
        public Router communications(int index) {
            return communications.get(index);
        }

        /** Stop the member's view and close its routers. The other members then accuse and remove it. */
        public void stopMember(int index) {
            if (!stopped.add(index)) {
                return;
            }
            views.get(index).stop();
            communications.get(index).close(Duration.ofSeconds(0));
            gateways.get(index).close(Duration.ofSeconds(0));
        }

        /**
         * Start a stopped member again with a new view and new routers. The view is not started; register its
         * listeners and then call {@link #join(int, Duration)}.
         *
         * @param index  the stopped member
         * @param member the identity to start with: the old one, rebuilt, keeps the member's digest; a new one is a new
         *               member that takes the old one's place in this cluster
         */
        public View replaceMember(int index, ControlledIdentifierMember member) {
            if (!stopped.remove(index)) {
                throw new IllegalStateException("Member " + index + " is running");
            }
            var previous = new ArrayList<>(members.keySet());
            var order = new LinkedHashMap<Digest, ControlledIdentifierMember>();
            for (int i = 0; i < previous.size(); i++) {
                var next = i == index ? member : members.get(previous.get(i));
                order.put(next.getId(), next);
            }
            members.clear();
            members.putAll(order);
            var node = nodes.apply(member);
            views.set(index, node.view());
            communications.set(index, node.communications());
            gateways.set(index, node.gateway());
            return node.view();
        }

        /** Start the view made by {@link #replaceMember}, seeded by a running member. */
        public void join(int index, Duration gossipDuration) throws InterruptedException {
            var seed = IntStream.range(0, views.size())
                                .filter(i -> i != index && !stopped.contains(i))
                                .mapToObj(i -> new Seed(getMember(i).getIdentifier().getIdentifier(), "0"))
                                .findFirst()
                                .orElseThrow(() -> new IllegalStateException("No member is running"));
            views.get(index).start(() -> {
            }, gossipDuration, List.of(seed));
        }

        /** Wait until every running view counts exactly the given number of active members. */
        public boolean awaitActive(int count, Duration timeout) {
            return Utils.waitForCondition((int) timeout.toMillis(), 20, () -> IntStream.range(0, views.size())
                                                                                  .filter(i -> !stopped.contains(i))
                                                                                  .allMatch(i -> views.get(i)
                                                                                                      .getContext()
                                                                                                      .activeCount()
                                                                                  == count));
        }

        public List<View> getViews() {
            return Collections.unmodifiableList(views);
        }

        public View getView(int index) {
            return views.get(index);
        }

        public Map<Digest, ControlledIdentifierMember> getMembers() {
            return Collections.unmodifiableMap(members);
        }

        public ControlledIdentifierMember getMember(int index) {
            return new ArrayList<>(members.values()).get(index);
        }

        public KERL.AppendKERL getKerl() {
            return kerl;
        }

        public int getCardinality() {
            return cardinality;
        }

        /**
         * Bootstrap and start all views in the cluster.
         * <p>
         * Uses the first node as the bootstrap seed, then starts all other nodes.
         * Waits for all views to stabilize with full membership.
         *
         * @param gossipDuration duration between gossip rounds
         * @param timeoutSeconds maximum time to wait for stabilization
         * @return true if cluster stabilized successfully
         */
        public boolean bootstrapAndStart(Duration gossipDuration, int timeoutSeconds) throws InterruptedException {
            // A member stopped before this is left out; it can join later with replaceMember and join
            var starting = IntStream.range(0, views.size()).filter(i -> !stopped.contains(i)).boxed().toList();
            var first = starting.getFirst();

            // Create seeds from the first member that starts
            var seeds = List.of(new Seed(getMember(first).getIdentifier().getIdentifier(), "0"));

            // Bootstrap first node (seed node)
            var countdown = new AtomicReference<>(new CountDownLatch(1));
            views.get(first).start(() -> countdown.get().countDown(), gossipDuration, Collections.emptyList());

            if (!countdown.get().await(timeoutSeconds, TimeUnit.SECONDS)) {
                return false;  // Kernel did not bootstrap
            }

            // Start remaining views with seed
            countdown.set(new CountDownLatch(starting.size() - 1));
            starting.subList(1, starting.size())
                    .forEach(i -> views.get(i).start(() -> countdown.get().countDown(), gossipDuration, seeds));

            if (!countdown.get().await(timeoutSeconds, TimeUnit.SECONDS)) {
                return false;  // Views did not start
            }

            // Wait for full stabilization
            return Utils.waitForCondition(timeoutSeconds * 1000, 100, () ->
                starting.stream().allMatch(i -> views.get(i).getContext().activeCount() == starting.size())
            );
        }

        /**
         * Get nodes that haven't reached full cardinality.
         */
        public List<String> getUnstableNodes() {
            return views.stream()
                        .filter(v -> v.getContext().activeCount() != cardinality)
                        .map(v -> String.format("%s: %d/%d",
                                                v.getNode().getId(),
                                                v.getContext().activeCount(),
                                                cardinality))
                        .toList();
        }

        @Override
        public void close() {
            IntStream.range(0, views.size()).forEach(this::stopMember);
        }
    }

    private int    cardinality = 12;
    private int    bias        = DEFAULT_BIAS;
    private double pByz        = DEFAULT_P_BYZ;
    private byte[] seed        = new byte[]{6, 6, 6};
    private List<ControlledIdentifierMember> identities;
    private KERL.AppendKERL                  identityKerl;
    private RouterFactory                    routerFactory;
    private Function<ControlledIdentifierMember, VoteStore> voteStores = member -> VoteStore.NONE;

    /**
     * Set the number of nodes in the cluster.
     */
    public TestClusterBuilder cardinality(int cardinality) {
        this.cardinality = cardinality;
        return this;
    }

    /**
     * Set the bias parameter for the DynamicContext.
     */
    public TestClusterBuilder bias(int bias) {
        this.bias = bias;
        return this;
    }

    /**
     * Set the Byzantine fault probability.
     */
    public TestClusterBuilder pByz(double pByz) {
        this.pByz = pByz;
        return this;
    }

    /**
     * Set the random seed for reproducible tests.
     */
    public TestClusterBuilder seed(byte[] seed) {
        this.seed = seed;
        return this;
    }

    /**
     * Use these identities instead of generating them; the KERL has to hold the key events of every one of them, and of
     * any that later replaces one.
     */
    public TestClusterBuilder identities(List<ControlledIdentifierMember> identities, KERL.AppendKERL kerl) {
        this.identities = List.copyOf(identities);
        this.identityKerl = kerl;
        this.cardinality = identities.size();
        return this;
    }

    /**
     * Where a member's view keeps what it has voted. The default keeps nothing, so that a view started again is another
     * run, whose votes do not count until a view lists it.
     */
    public TestClusterBuilder voteStores(Function<ControlledIdentifierMember, VoteStore> voteStores) {
        this.voteStores = voteStores;
        return this;
    }

    /** How the routers are made. The default is {@link #localRouters}. */
    public TestClusterBuilder routers(RouterFactory routerFactory) {
        this.routerFactory = routerFactory;
        return this;
    }

    /**
     * Build the test cluster.
     * <p>
     * Creates all Views and Routers but does NOT start them.
     * Call {@link TestCluster#bootstrapAndStart(Duration, int)} to start.
     *
     * @return the test cluster
     */
    public TestCluster build() {
        try {
            var registry = new SimpleMeterRegistry();
            var routers = routerFactory != null ? routerFactory : localRouters(registry);
            final KERL.AppendKERL kerl;
            final List<ControlledIdentifierMember> built;
            if (identities != null) {
                kerl = identityKerl;
                built = identities.stream().sorted(Comparator.comparing(ControlledIdentifierMember::getId)).toList();
            } else {
                // Use deterministic entropy for reproducible tests
                var entropy = SecureRandom.getInstance("SHA1PRNG");
                entropy.setSeed(seed);

                // Create Stereotomy identity manager
                kerl = new MemKERL(DigestAlgorithm.DEFAULT);
                var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);

                // Generate controlled identifiers (one per node)
                Map<Digest, ControlledIdentifier<SelfAddressingIdentifier>> generated =
                    IntStream.range(0, cardinality)
                             .mapToObj(i -> stereotomy.newIdentifier())
                             .collect(Collectors.toMap(
                                 controlled -> controlled.getIdentifier().getDigest(),
                                 controlled -> controlled,
                                 (a, b) -> a,
                                 TreeMap::new
                             ));
                built = generated.values().stream().map(ControlledIdentifierMember::new).toList();
            }

            var members = built.stream()
                               .collect(Collectors.toMap(
                                   ControlledIdentifierMember::getId,
                                   m -> m,
                                   (a, b) -> a,
                                   LinkedHashMap::new
                               ));

            // Build parameters
            var parameters = Parameters.newBuilder()
                                       .setMaxPending(20)
                                       .setMaximumTxfr(5)
                                       .build();

            // Context builder
            var ctxBuilder = DynamicContext.<Participant>newBuilder()
                                           .setBias(bias)
                                           .setpByz(pByz)
                                           .setCardinality(cardinality);

            // Unique prefixes for this cluster
            var prefix = UUID.randomUUID().toString();
            var gatewayPrefix = UUID.randomUUID().toString();

            Function<ControlledIdentifierMember, Node> nodes = member -> {
                DynamicContext<Participant> context = ctxBuilder.build();
                var metrics = new MicrometerFireflyMetrics(context.getId(), registry);

                // Create communication router
                var comms = routers.router(prefix, member);

                // Create gateway router (for view changes)
                var gateway = routers.router(gatewayPrefix, member);

                comms.start();
                gateway.start();

                // Create View with gateway (matches E2ETest pattern)
                var view = new View(
                    context,
                    member,
                    "0",                    // endpoint - "0" for dynamic allocation
                    EventValidation.NONE,   // EventValidation - NONE for testing
                    Verifiers.from(kerl),
                    comms,
                    parameters,
                    gateway,                // gateway router
                    DigestAlgorithm.DEFAULT,
                    metrics,
                    voteStores.apply(member)
                );
                return new Node(view, comms, gateway);
            };

            return new TestCluster(members.values().stream().map(nodes).toList(), members, kerl, nodes);

        } catch (Exception e) {
            throw new RuntimeException("Failed to build test cluster", e);
        }
    }

    /**
     * Convenience method: build and start a cluster with default settings.
     *
     * @param nodeCount number of nodes
     * @return started and stabilized cluster
     */
    public static TestCluster buildAndStart(int nodeCount) throws InterruptedException {
        var cluster = new TestClusterBuilder()
            .cardinality(nodeCount)
            .build();

        if (!cluster.bootstrapAndStart(Duration.ofMillis(5), 30)) {
            cluster.close();
            throw new RuntimeException("Cluster failed to stabilize: " + cluster.getUnstableNodes());
        }

        return cluster;
    }
}
