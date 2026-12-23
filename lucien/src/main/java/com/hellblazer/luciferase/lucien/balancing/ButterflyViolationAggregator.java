/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Aggregates 2:1 balance violations across partitions using butterfly pattern.
 * Achieves O(P * log P) message complexity instead of O(P^2).
 *
 * <p>The butterfly pattern ensures all partitions exchange information in
 * ceil(log2(P)) rounds. In each round r, partition p communicates with
 * partner p XOR 2^r.
 *
 * <p>Violations are deduplicated using a composite key of (localKey, ghostKey)
 * to handle cases where the same violation is reported by multiple partitions.
 *
 * <p>Operates entirely on domain types ({@link ViolationBatch}, {@link TwoOneBalanceChecker.BalanceViolation});
 * the exchanger function is the seam to the transport, supplied by the caller.
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @see ButterflyPattern
 * @author hal.hildebrand
 */
public class ButterflyViolationAggregator<Key extends SpatialKey<Key>> {

    private static final Logger log = LoggerFactory.getLogger(ButterflyViolationAggregator.class);

    private final int myRank;
    private final int totalPartitions;
    private final BiFunction<Integer, ViolationBatch<Key>, ViolationBatch<Key>> violationExchanger;
    private volatile Clock clock;

    /**
     * Creates a new butterfly violation aggregator.
     *
     * @param myRank this partition's rank (0 to P-1)
     * @param totalPartitions total number of partitions P
     * @param violationExchanger function to exchange violations with a partner
     * @throws IllegalArgumentException if parameters invalid
     * @throws NullPointerException if violationExchanger is null
     */
    public ButterflyViolationAggregator(int myRank, int totalPartitions,
                                       BiFunction<Integer, ViolationBatch<Key>, ViolationBatch<Key>> violationExchanger) {
        this(myRank, totalPartitions, violationExchanger, Clock.system());
    }

    /**
     * As {@link #ButterflyViolationAggregator(int, int, BiFunction)}, with the time source that stamps each batch.
     *
     * @param clock the clock to use; must not be null
     */
    public ButterflyViolationAggregator(int myRank, int totalPartitions,
                                       BiFunction<Integer, ViolationBatch<Key>, ViolationBatch<Key>> violationExchanger,
                                       Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        if (totalPartitions <= 0) {
            throw new IllegalArgumentException("totalPartitions must be positive, got " + totalPartitions);
        }
        if (myRank < 0 || myRank >= totalPartitions) {
            throw new IllegalArgumentException(
                "myRank must be in [0, totalPartitions), got " + myRank + " with totalPartitions=" + totalPartitions);
        }
        Objects.requireNonNull(violationExchanger, "violationExchanger cannot be null");

        this.myRank = myRank;
        this.totalPartitions = totalPartitions;
        this.violationExchanger = violationExchanger;

        log.debug("ButterflyViolationAggregator initialized for rank {} of {} partitions",
                 myRank, totalPartitions);
    }

    /**
     * Inject a clock for deterministic batch timestamps (Luciferase-mt7hi).
     *
     * @param clock the clock to use; must not be null
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Aggregates violations across all partitions using butterfly pattern.
     *
     * <p>Algorithm:
     * <pre>
     * for round = 0 to ceil(log2(P)) - 1:
     *     partner = myRank XOR (1 << round)
     *     if partner < totalPartitions:
     *         send myViolations to partner
     *         receive partnerViolations from partner
     *         merge into aggregatedSet (deduplicate)
     * return aggregatedSet
     * </pre>
     *
     * @param localViolations this partition's local violations
     * @return set of all violations from all partitions (deduplicated)
     * @throws NullPointerException if localViolations is null
     */
    public Set<TwoOneBalanceChecker.BalanceViolation<Key>> aggregateViolations(
            List<TwoOneBalanceChecker.BalanceViolation<Key>> localViolations) {
        Objects.requireNonNull(localViolations, "localViolations cannot be null");

        // Use LinkedHashMap for deduplication while preserving insertion order
        var aggregatedViolations = new LinkedHashMap<ViolationKey, TwoOneBalanceChecker.BalanceViolation<Key>>();

        // Add local violations
        for (var violation : localViolations) {
            var key = new ViolationKey(violation);
            aggregatedViolations.put(key, violation);
        }

        // Single partition - no exchange needed
        if (totalPartitions == 1) {
            log.debug("Single partition - no exchange needed");
            return new LinkedHashSet<>(aggregatedViolations.values());
        }

        // Calculate number of rounds needed
        int rounds = ButterflyPattern.requiredRounds(totalPartitions);
        log.debug("Starting butterfly aggregation: {} rounds for {} partitions", rounds, totalPartitions);

        // Execute butterfly pattern rounds
        for (int round = 0; round < rounds; round++) {
            int partner = ButterflyPattern.getPartner(myRank, round, totalPartitions);

            if (partner < 0) {
                // No valid partner in this round (non-power-of-2 edge case)
                log.debug("Round {}: no valid partner for rank {}", round, myRank);
                continue;
            }

            log.debug("Round {}: exchanging with partner {}", round, partner);

            // Exchange violations with partner
            var receivedBatch = exchangeWithPartner(partner, round, aggregatedViolations.values());

            // Merge received violations (deduplicate)
            for (var violation : receivedBatch.violations()) {
                var key = new ViolationKey(violation);
                aggregatedViolations.putIfAbsent(key, violation);
            }

            log.debug("Round {}: aggregated set now contains {} violations",
                     round, aggregatedViolations.size());
        }

        log.debug("Butterfly aggregation complete: {} total violations", aggregatedViolations.size());
        return new LinkedHashSet<>(aggregatedViolations.values());
    }

    /**
     * Exchanges violations with a partner partition.
     *
     * @param partner partner rank
     * @param round round number
     * @param violations current aggregated violations to send
     * @return violations received from partner
     */
    private ViolationBatch<Key> exchangeWithPartner(int partner, int round,
                                                   Collection<TwoOneBalanceChecker.BalanceViolation<Key>> violations) {
        // Build batch to send (includes local + previously received)
        var batch = new ViolationBatch<>(myRank, partner, round, new ArrayList<>(violations), clock.currentTimeMillis());

        log.debug("Sending {} violations to partner {} in round {}", violations.size(), partner, round);

        // Exchange with partner using the provided exchanger function
        var receivedBatch = violationExchanger.apply(partner, batch);

        // The BiFunction contract permits a null return. DistributedViolationAggregator's exchanger
        // never returns null, but guard defensively so an alternative/future exchanger cannot NPE the
        // aggregation; treat null as "no violations received from this partner" (Luciferase-xb5).
        if (receivedBatch == null) {
            log.warn("Violation exchanger returned null for partner {} in round {}; treating as empty batch",
                     partner, round);
            return new ViolationBatch<>(myRank, partner, round, List.of(), clock.currentTimeMillis());
        }

        log.debug("Received {} violations from partner {} in round {}",
                 receivedBatch.violations().size(), partner, round);

        return receivedBatch;
    }

    /**
     * Composite key for violation deduplication.
     * Uses localKey and ghostKey to uniquely identify violations.
     */
    private static final class ViolationKey {
        // Store the actual spatial keys, not just their hashCodes: two distinct violations whose
        // keys merely collide on hashCode must NOT be deduplicated into one (which would silently
        // drop a real violation). equals/hashCode delegate to the keys' own equals/hashCode, so
        // a hash collision is resolved by a true key comparison (Luciferase-xb5).
        private final Object localKey;
        private final Object ghostKey;

        ViolationKey(TwoOneBalanceChecker.BalanceViolation<?> violation) {
            this.localKey = violation.localKey();
            this.ghostKey = violation.ghostKey();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ViolationKey that)) return false;
            return Objects.equals(localKey, that.localKey) && Objects.equals(ghostKey, that.ghostKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(localKey, ghostKey);
        }
    }
}
