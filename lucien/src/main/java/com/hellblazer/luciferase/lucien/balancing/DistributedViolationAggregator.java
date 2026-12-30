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

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

/**
 * Distributed violation aggregator using a {@link ViolationExchange} port for cross-partition exchange.
 *
 * <p>Wraps {@link ButterflyViolationAggregator} with network communication via the domain exchange port.
 * Provides timeout handling, retry logic, and metrics for distributed operation.
 *
 * <p>Configuration:
 * <ul>
 *   <li>Timeout: 5 seconds per exchange
 *   <li>Retries: 1 retry on transient failures
 *   <li>Failure handling: Graceful degradation - continues with partial results
 * </ul>
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @author hal.hildebrand
 */
public class DistributedViolationAggregator<Key extends SpatialKey<Key>> {

    private static final Logger log = LoggerFactory.getLogger(DistributedViolationAggregator.class);
    private static final long DEFAULT_TIMEOUT_MILLIS = 5000;
    private static final int MAX_RETRIES = 1;
    private static final int DROPPED_RANKS_NAMED = 16;

    private final int totalPartitions;
    private final ViolationExchange<Key> exchange;
    private final int myRank;
    private final long timeoutMillis;
    private volatile Clock clock;
    private final Clock aggregatorClock = new DelegatingClock(() -> clock);

    // Metrics
    private final AtomicLong successfulExchanges;
    private final AtomicLong failedExchanges;
    private final AtomicLong retries;
    private final AtomicLong timeouts;
    private final Map<Integer, Long> exchangeLatencies;

    // What partners' batches named as missing and was not taken over, a log for each reason so that each is summed up.
    // A number that is no partition is a partner's fault; a partner that did not hear from this rank is expected.
    private final FailureLog noSuchPartition =
    FailureLog.oncePerIntervalAtWarn("Taking over a partner's missing ranks", log, aggregatorClock::currentTimeMillis);
    private final FailureLog namedThisRank   =
    FailureLog.oncePerIntervalNotice("Passing over this rank where a partner names it missing", log,
                                     aggregatorClock::currentTimeMillis);

    /**
     * Creates a new distributed violation aggregator with default timeout.
     *
     * @param myRank this partition's rank
     * @param totalPartitions total number of partitions
     * @param exchange the violation-exchange port for network communication
     */
    public DistributedViolationAggregator(int myRank, int totalPartitions, ViolationExchange<Key> exchange) {
        this(myRank, totalPartitions, exchange, DEFAULT_TIMEOUT_MILLIS);
    }

    /**
     * Creates a new distributed violation aggregator with custom timeout.
     *
     * @param myRank this partition's rank
     * @param totalPartitions total number of partitions
     * @param exchange the violation-exchange port for network communication
     * @param timeoutMillis timeout for each exchange in milliseconds
     */
    public DistributedViolationAggregator(int myRank, int totalPartitions,
                                         ViolationExchange<Key> exchange, long timeoutMillis) {
        this(myRank, totalPartitions, exchange, timeoutMillis, Clock.system());
    }

    /**
     * Creates a new distributed violation aggregator with custom timeout and time source.
     *
     * @param myRank this partition's rank
     * @param totalPartitions total number of partitions
     * @param exchange the violation-exchange port for network communication
     * @param timeoutMillis timeout for each exchange in milliseconds
     * @param clock time source for exchange latencies and batch timestamps
     */
    public DistributedViolationAggregator(int myRank, int totalPartitions,
                                         ViolationExchange<Key> exchange, long timeoutMillis, Clock clock) {
        Objects.requireNonNull(exchange, "exchange cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive: " + timeoutMillis);
        }

        this.myRank = myRank;
        this.totalPartitions = totalPartitions;
        this.exchange = exchange;
        this.timeoutMillis = timeoutMillis;
        this.successfulExchanges = new AtomicLong(0);
        this.failedExchanges = new AtomicLong(0);
        this.retries = new AtomicLong(0);
        this.timeouts = new AtomicLong(0);
        this.exchangeLatencies = new ConcurrentHashMap<>();

        // Reject a rank or partition count the butterfly pattern cannot take, now rather than at the first call
        new ButterflyViolationAggregator<Key>(myRank, totalPartitions, (partner, batch) -> null, aggregatorClock);

        log.debug("DistributedViolationAggregator initialized for rank {} of {} partitions (timeout: {}ms)",
                 myRank, totalPartitions, timeoutMillis);
    }

    /**
     * Inject a clock for deterministic latencies and batch timestamps (Luciferase-mt7hi).
     *
     * @param clock the clock to use; must not be null
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Aggregates violations across all partitions using distributed butterfly pattern.
     *
     * @param localViolations this partition's local violations
     * @return set of all violations from all partitions (deduplicated), which says whether it is
     *         {@linkplain AggregatedViolations#partial() partial}
     * @throws NullPointerException if localViolations is null
     */
    public AggregatedViolations<Key> aggregateDistributed(
            List<TwoOneBalanceChecker.BalanceViolation<Key>> localViolations) {
        Objects.requireNonNull(localViolations, "localViolations cannot be null");

        log.debug("Starting distributed violation aggregation with {} local violations", localViolations.size());

        var startTime = clock.currentTimeMillis();
        var missing = new ConcurrentSkipListSet<Integer>();
        var butterfly = new ButterflyViolationAggregator<>(myRank, totalPartitions, createExchanger(missing),
                                                           aggregatorClock);
        var result = new AggregatedViolations<>(butterfly.aggregateViolations(localViolations), missing);
        var duration = clock.currentTimeMillis() - startTime;

        log.info("Distributed aggregation complete: {} total violations in {}ms (success: {}, failures: {}, retries: {})",
                result.size(), duration, successfulExchanges.get(), failedExchanges.get(), retries.get());

        if (result.partial()) {
            log.warn("Aggregation is partial: nothing was received from partner(s) {}", result.missingPartners());
        }
        return result;
    }

    /**
     * The violations an aggregation gathered, and the ranks it may be short of: partners this rank did not hear from,
     * and those that a batch it received named. With any of those the set is what could be gathered, not every
     * partition's violations.
     */
    public static final class AggregatedViolations<K extends SpatialKey<K>>
    extends LinkedHashSet<TwoOneBalanceChecker.BalanceViolation<K>> {
        private static final long serialVersionUID = 1L;

        private final List<Integer> missingPartners;

        private AggregatedViolations(Set<TwoOneBalanceChecker.BalanceViolation<K>> violations,
                                     Collection<Integer> missingPartners) {
            super(violations);
            this.missingPartners = List.copyOf(missingPartners);
        }

        /**
         * The ranks whose exchange failed, timed out or was skipped for want of a connection, here or on a rank whose
         * batch reached this one, in order.
         */
        public List<Integer> missingPartners() {
            return missingPartners;
        }

        /** Whether some partner was not heard from, here or on the way. */
        public boolean partial() {
            return !missingPartners.isEmpty();
        }
    }

    /**
     * Creates an exchanger function with timeout and retry handling, backed by the exchange port, that adds to
     * {@code missing} each partner it gets nothing from, and what the batches received say is missing. Each batch sent
     * carries what {@code missing} holds by then, so that the partner's result is partial too.
     */
    private BiFunction<Integer, ViolationBatch<Key>, ViolationBatch<Key>> createExchanger(Set<Integer> missing) {
        return (partner, batch) -> {
            var startTime = clock.currentTimeMillis();
            var outgoing = new ViolationBatch<>(batch.requesterRank(), batch.responderRank(), batch.roundNumber(),
                                                batch.violations(), batch.timestamp(), List.copyOf(missing));

            // Try exchange with retry on transient failures
            for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
                try {
                    if (attempt > 0) {
                        retries.incrementAndGet();
                        log.debug("Retry attempt {} for exchange with partner {}", attempt, partner);
                    }

                    var responseBatch = exchangeWithin(outgoing);

                    // A null response signals a skipped exchange (no connection); fall through to the
                    // empty-batch fallback without counting it as a success (graceful degradation).
                    if (responseBatch != null) {
                        successfulExchanges.incrementAndGet();
                        addMissing(missing, partner, responseBatch.missingRanks());
                        var latency = clock.currentTimeMillis() - startTime;
                        exchangeLatencies.put(partner, latency);

                        log.debug("Successfully exchanged {} violations with partner {} ({}ms, {} received)",
                                 batch.violations().size(), partner, latency,
                                 responseBatch.violations().size());

                        // Return partner's violations for merging
                        return responseBatch;
                    }

                } catch (BalanceExchangeException e) {
                    if (e.isTimeout()) {
                        timeouts.incrementAndGet();
                        log.warn("Exchange with partner {} timed out after {}ms",
                                partner, clock.currentTimeMillis() - startTime);
                        failedExchanges.incrementAndGet();
                        break; // Don't retry timeouts
                    }

                    if (!e.isTransient() || attempt == MAX_RETRIES) {
                        log.error("Exchange with partner {} failed: {} (attempt {}/{})",
                                 partner, e.getMessage(), attempt + 1, MAX_RETRIES + 1);
                        failedExchanges.incrementAndGet();
                        break;
                    }

                    log.debug("Transient failure on exchange with partner {}: {}, will retry",
                             partner, e.getMessage());

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Interrupted during exchange with partner {}", partner);
                    failedExchanges.incrementAndGet();
                    break;

                } catch (Exception e) {
                    log.error("Unexpected error exchanging with partner {}: {}",
                             partner, e.getMessage(), e);
                    failedExchanges.incrementAndGet();
                    break;
                }
            }

            // Return empty batch on failure - aggregation continues with partial results, which the result says
            missing.add(partner);
            return new ViolationBatch<>(partner, myRank, batch.roundNumber(), List.of(), clock.currentTimeMillis());
        };
    }

    /**
     * Add to {@code missing} the ranks {@code partner}'s batch names as missing, and log those that are not added: this
     * rank has its own violations, whoever else did not hear from it, and a number that is no partition is not passed
     * on, since a server refuses a batch that names too many.
     */
    private void addMissing(Set<Integer> missing, int partner, List<Integer> named) {
        var noPartition = new TreeSet<Integer>();
        var own = false;
        for (var rank : named) {
            if (rank < 0 || rank >= totalPartitions) {
                noPartition.add(rank);
            } else if (rank == myRank) {
                own = true;
            } else {
                missing.add(rank);
            }
        }
        if (!noPartition.isEmpty()) {
            var shown = noPartition.stream().limit(DROPPED_RANKS_NAMED).toList();
            var rest = noPartition.size() - shown.size();
            noSuchPartition.failedWithout("no partition", "Dropped missing rank(s) " + shown
                                                       + (rest > 0 ? " and " + rest + " more" : "")
                                                       + " named by partner " + partner + ": none of the "
                                                       + totalPartitions + " partitions");
        }
        if (own) {
            namedThisRank.failedWithout("own rank", "Dropped missing rank [" + myRank + "] named by partner " + partner
                                                   + ": this rank, which has its own violations");
        }
    }

    /**
     * One call of the exchange port, bounded by {@code timeoutMillis}. The port blocks and its partner may never
     * answer, so the call runs on a thread of its own, which is interrupted when the caller stops waiting.
     */
    private ViolationBatch<Key> exchangeWithin(ViolationBatch<Key> batch)
    throws BalanceExchangeException, InterruptedException, ExecutionException {
        var call = new FutureTask<ViolationBatch<Key>>(() -> exchange.exchangeViolations(batch));
        Thread.ofVirtual().name("violation-exchange-" + myRank).start(call);
        try {
            return call.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new BalanceExchangeException("No answer within " + timeoutMillis + "ms", e, false, true);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BalanceExchangeException cause) {
                throw cause;
            }
            throw e;
        } finally {
            call.cancel(true); // no effect on a call that has returned
        }
    }

    /**
     * Gets aggregation metrics for monitoring.
     *
     * @return map of metrics
     */
    public Map<String, Object> getMetrics() {
        return Map.of(
            "rank", myRank,
            "successfulExchanges", successfulExchanges.get(),
            "failedExchanges", failedExchanges.get(),
            "retries", retries.get(),
            "timeouts", timeouts.get(),
            "avgLatencyMs", exchangeLatencies.isEmpty() ? 0.0 :
                exchangeLatencies.values().stream().mapToLong(Long::longValue).average().orElse(0.0)
        );
    }

    /**
     * Resets metrics counters.
     */
    public void resetMetrics() {
        successfulExchanges.set(0);
        failedExchanges.set(0);
        retries.set(0);
        timeouts.set(0);
        exchangeLatencies.clear();
    }

    /**
     * Shuts down the aggregator and releases resources.
     */
    public void shutdown() {
        log.info("Shutting down DistributedViolationAggregator for rank {} " +
                "(exchanges: {} successful, {} failed, {} retries, {} timeouts)",
                myRank, successfulExchanges.get(), failedExchanges.get(),
                retries.get(), timeouts.get());
    }
}
