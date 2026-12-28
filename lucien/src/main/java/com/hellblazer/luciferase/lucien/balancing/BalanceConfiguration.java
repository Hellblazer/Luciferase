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

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration options for parallel balancing operations.
 *
 * <p>This configuration controls the behavior of distributed tree balancing across
 * multiple partitions, including termination criteria, timeouts, and performance tuning.
 *
 * <p>Thread-safe and immutable after construction.
 *
 * @author hal.hildebrand
 */
public final class BalanceConfiguration {

    /** Default maximum number of balancing rounds (O(log P) expected) */
    public static final int DEFAULT_MAX_ROUNDS = 10;

    /** Default timeout per round */
    public static final Duration DEFAULT_TIMEOUT_PER_ROUND = Duration.ofSeconds(5);

    /** Default batch size for ghost exchanges */
    public static final int DEFAULT_BATCH_SIZE = 100;

    /** Default refinement threshold (20% imbalance tolerance) */
    public static final double DEFAULT_REFINEMENT_THRESHOLD = 0.2;

    /** Default number of round timeouts the end of a round is waited for */
    public static final int DEFAULT_END_OF_ROUND_FACTOR = 3;

    /** Default number of rounds without confirmation after which a pushed ghost is reported. */
    public static final int DEFAULT_UNCONFIRMED_GHOST_ROUNDS = 3;

    private final int maxRounds;
    private final Duration timeoutPerRound;
    private final int batchSize;
    private final double refinementThreshold;
    private final int endOfRoundFactor;
    private final int unconfirmedGhostRounds;

    /**
     * Create a new balance configuration with specified parameters.
     *
     * @param maxRounds the maximum number of balancing rounds
     * @param timeoutPerRound the timeout for each round
     * @param batchSize the batch size for ghost exchanges
     * @param refinementThreshold the refinement threshold (0.0 to 1.0)
     * @throws IllegalArgumentException if parameters are invalid
     */
    public BalanceConfiguration(int maxRounds, Duration timeoutPerRound, int batchSize, double refinementThreshold) {
        this(maxRounds, timeoutPerRound, batchSize, refinementThreshold, DEFAULT_END_OF_ROUND_FACTOR);
    }

    /**
     * As {@link #BalanceConfiguration(int, Duration, int, double)}, with the number of round timeouts the end of a
     * round is waited for.
     *
     * @param endOfRoundFactor see {@link #endOfRoundFactor()}, positive
     * @throws IllegalArgumentException if parameters are invalid
     */
    public BalanceConfiguration(int maxRounds, Duration timeoutPerRound, int batchSize, double refinementThreshold,
                                int endOfRoundFactor) {
        this(maxRounds, timeoutPerRound, batchSize, refinementThreshold, endOfRoundFactor,
             DEFAULT_UNCONFIRMED_GHOST_ROUNDS);
    }

    private BalanceConfiguration(int maxRounds, Duration timeoutPerRound, int batchSize, double refinementThreshold,
                                 int endOfRoundFactor, int unconfirmedGhostRounds) {
        // Check for null first before accessing methods
        Objects.requireNonNull(timeoutPerRound, "timeoutPerRound cannot be null");

        if (maxRounds <= 0) {
            throw new IllegalArgumentException("maxRounds must be positive: " + maxRounds);
        }
        if (timeoutPerRound.isNegative() || timeoutPerRound.isZero()) {
            throw new IllegalArgumentException("timeoutPerRound must be positive: " + timeoutPerRound);
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive: " + batchSize);
        }
        if (refinementThreshold < 0.0 || refinementThreshold > 1.0) {
            throw new IllegalArgumentException("refinementThreshold must be between 0.0 and 1.0: " + refinementThreshold);
        }
        if (endOfRoundFactor <= 0) {
            throw new IllegalArgumentException("endOfRoundFactor must be positive: " + endOfRoundFactor);
        }

        this.maxRounds = maxRounds;
        this.timeoutPerRound = timeoutPerRound;
        this.batchSize = batchSize;
        this.refinementThreshold = refinementThreshold;
        this.endOfRoundFactor = endOfRoundFactor;
        if (unconfirmedGhostRounds <= 0) {
            throw new IllegalArgumentException("unconfirmedGhostRounds must be positive: " + unconfirmedGhostRounds);
        }
        this.unconfirmedGhostRounds = unconfirmedGhostRounds;
    }

    /**
     * Create a configuration with default values.
     *
     * @return a default configuration
     */
    public static BalanceConfiguration defaultConfig() {
        return new BalanceConfiguration(
            DEFAULT_MAX_ROUNDS,
            DEFAULT_TIMEOUT_PER_ROUND,
            DEFAULT_BATCH_SIZE,
            DEFAULT_REFINEMENT_THRESHOLD
        );
    }

    /**
     * Get the maximum number of balancing rounds.
     *
     * @return the maximum rounds
     */
    public int maxRounds() {
        return maxRounds;
    }

    /**
     * Get the timeout per round: the longest a refinement round waits for its neighbours, for their responses and the
     * ghost re-synchronization that follows together. Three quarters of it, from when the requests are sent, are for
     * the responses; the re-synchronization has the rest and whatever the responses left of theirs. The round's own
     * local work does not count. The ghost exchange that precedes the rounds waits no longer than this either, and the
     * barrier and all-reduce that end a round no longer than {@link #endOfRoundFactor()} times this.
     *
     * @return the timeout duration
     */
    public Duration timeoutPerRound() {
        return timeoutPerRound;
    }

    /**
     * Get the number of round timeouts that the barrier and all-reduce at the end of a round are waited for. Another
     * partition may still be in its ghost exchange, its round or its local work when this one arrives.
     *
     * @return the factor, 3 unless set
     */
    public int endOfRoundFactor() {
        return endOfRoundFactor;
    }

    /**
     * Get the batch size for ghost exchanges.
     *
     * @return the batch size
     */
    public int batchSize() {
        return batchSize;
    }

    /**
     * Get the refinement threshold.
     *
     * @return the refinement threshold (0.0 to 1.0)
     */
    public double refinementThreshold() {
        return refinementThreshold;
    }

    /**
     * Create a new configuration with a different max rounds.
     *
     * @param newMaxRounds the new max rounds value
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withMaxRounds(int newMaxRounds) {
        return new BalanceConfiguration(newMaxRounds, timeoutPerRound, batchSize, refinementThreshold, endOfRoundFactor,
                                        unconfirmedGhostRounds);
    }

    /**
     * Create a new configuration with a different timeout per round.
     *
     * @param newTimeout the new timeout value
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withTimeoutPerRound(Duration newTimeout) {
        return new BalanceConfiguration(maxRounds, newTimeout, batchSize, refinementThreshold, endOfRoundFactor,
                                        unconfirmedGhostRounds);
    }

    /**
     * Create a new configuration with a different batch size.
     *
     * @param newBatchSize the new batch size value
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withBatchSize(int newBatchSize) {
        return new BalanceConfiguration(maxRounds, timeoutPerRound, newBatchSize, refinementThreshold, endOfRoundFactor,
                                        unconfirmedGhostRounds);
    }

    /**
     * Create a new configuration with a different refinement threshold.
     *
     * @param newThreshold the new refinement threshold
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withRefinementThreshold(double newThreshold) {
        return new BalanceConfiguration(maxRounds, timeoutPerRound, batchSize, newThreshold, endOfRoundFactor,
                                        unconfirmedGhostRounds);
    }

    /**
     * Create a new configuration with a different end-of-round factor.
     *
     * @param newFactor see {@link #endOfRoundFactor()}, positive
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withEndOfRoundFactor(int newFactor) {
        return new BalanceConfiguration(maxRounds, timeoutPerRound, batchSize, refinementThreshold, newFactor,
                                        unconfirmedGhostRounds);
    }

    /**
     * Get the number of rounds after which a ghost that was pushed to this partition is reported in
     * {@link BalanceResult#unconfirmedGhosts()}: rounds in which a request about its cell went out, was not reported
     * failed, and no answer listed it. A request still unanswered when the round stops waiting for it is such a round;
     * one the exchange failed, or answered with {@link RefinementResponse#empty()}, before then is not. Rounds are
     * those of one balance, so a value above {@link #maxRounds()} reports nothing.
     *
     * @return the number of rounds
     */
    public int unconfirmedGhostRounds() {
        return unconfirmedGhostRounds;
    }

    /**
     * Create a new configuration with a different number of rounds before a pushed ghost is reported as unconfirmed.
     *
     * @param newRounds see {@link #unconfirmedGhostRounds()}, positive
     * @return a new configuration with the updated value
     */
    public BalanceConfiguration withUnconfirmedGhostRounds(int newRounds) {
        return new BalanceConfiguration(maxRounds, timeoutPerRound, batchSize, refinementThreshold, endOfRoundFactor,
                                        newRounds);
    }

    @Override
    public String toString() {
        return String.format("BalanceConfiguration[maxRounds=%d, timeoutPerRound=%s, batchSize=%d, "
                             + "refinementThreshold=%.2f, endOfRoundFactor=%d, unconfirmedGhostRounds=%d]",
                             maxRounds, timeoutPerRound, batchSize, refinementThreshold, endOfRoundFactor,
                             unconfirmedGhostRounds);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;

        var other = (BalanceConfiguration) obj;
        return maxRounds == other.maxRounds &&
               batchSize == other.batchSize &&
               endOfRoundFactor == other.endOfRoundFactor &&
               unconfirmedGhostRounds == other.unconfirmedGhostRounds &&
               Double.compare(refinementThreshold, other.refinementThreshold) == 0 &&
               timeoutPerRound.equals(other.timeoutPerRound);
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxRounds, timeoutPerRound, batchSize, refinementThreshold, endOfRoundFactor,
                            unconfirmedGhostRounds);
    }
}
