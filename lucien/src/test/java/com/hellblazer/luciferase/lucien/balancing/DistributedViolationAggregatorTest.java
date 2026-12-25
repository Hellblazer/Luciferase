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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Tests for DistributedViolationAggregator - violation exchange via the {@link ViolationExchange} port.
 *
 * @author hal.hildebrand
 */
class DistributedViolationAggregatorTest {

    private ViolationExchange<MortonKey> mockExchange;
    private DistributedViolationAggregator<MortonKey> aggregator;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mockExchange = mock(ViolationExchange.class);
        aggregator = new DistributedViolationAggregator<>(0, 4, mockExchange);
    }

    @Test
    void testSuccessfulDistributedExchange() throws Exception {
        // Create local violations
        var localViolations = List.of(
            createViolation(1, 2, 5, 7, 2, 0),
            createViolation(3, 4, 6, 8, 2, 0)
        );

        // Mock successful responses with partner violations
        var partnerViolation1 = createViolation(5, 6, 7, 9, 2, 1);
        var partnerViolation2 = createViolation(7, 8, 8, 10, 2, 2);

        when(mockExchange.exchangeViolations(any()))
            .thenReturn(new ViolationBatch<>(1, 0, 0, List.of(partnerViolation1), System.currentTimeMillis()))
            .thenReturn(new ViolationBatch<>(2, 0, 1, List.of(partnerViolation2), System.currentTimeMillis()));

        // Execute aggregation
        var result = aggregator.aggregateDistributed(localViolations);

        // Verify we got results including partner violations
        assertNotNull(result);
        assertTrue(result.containsAll(localViolations));
        assertTrue(result.contains(partnerViolation1));
        assertTrue(result.contains(partnerViolation2));
        assertEquals(4, result.size());

        // Verify exchanges were made (2 rounds for 4 partitions)
        verify(mockExchange, times(2)).exchangeViolations(any());
    }

    @Test
    void testTimeoutHandling() throws Exception {
        // Create local violations
        var localViolations = List.of(
            createViolation(1, 2, 5, 7, 2, 0)
        );

        // Mock timeout on first call, success on second
        when(mockExchange.exchangeViolations(any()))
            .thenThrow(new BalanceExchangeException("deadline exceeded", false, true))
            .thenReturn(new ViolationBatch<>(2, 0, 1, List.of(), System.currentTimeMillis()));

        // Execute aggregation - should handle timeout gracefully
        var result = aggregator.aggregateDistributed(localViolations);

        // Should still return local violations despite timeout
        assertNotNull(result);
        assertTrue(result.containsAll(localViolations));

        // Verify both calls were attempted (timeout is not retried)
        verify(mockExchange, times(2)).exchangeViolations(any());
    }

    @Test
    void testRetryOnTransientFailure() throws Exception {
        // Create local violations
        var localViolations = List.of(
            createViolation(1, 2, 5, 7, 2, 0)
        );

        var callCount = new AtomicInteger(0);

        // Mock transient failure on first attempt, success on retry
        when(mockExchange.exchangeViolations(any()))
            .thenAnswer(invocation -> {
                if (callCount.getAndIncrement() == 0) {
                    throw new BalanceExchangeException("unavailable", true, false);
                }
                return new ViolationBatch<>(1, 0, 0, List.of(), System.currentTimeMillis());
            });

        // Execute aggregation
        var result = aggregator.aggregateDistributed(localViolations);

        // Should succeed after retry
        assertNotNull(result);
        assertTrue(result.containsAll(localViolations));

        // Verify retry happened (1 original + 1 retry for first round, plus second round)
        verify(mockExchange, atLeast(2)).exchangeViolations(any());
    }

    @Test
    void testPartialFailureDoesNotBlockAggregation() throws Exception {
        // Create local violations
        var localViolations = List.of(
            createViolation(1, 2, 5, 7, 2, 0)
        );

        // Mock first round fails permanently (transient + retry exhausted), second round succeeds
        when(mockExchange.exchangeViolations(any()))
            .thenThrow(new BalanceExchangeException("unavailable", true, false))
            .thenThrow(new BalanceExchangeException("unavailable", true, false))
            .thenReturn(new ViolationBatch<>(2, 0, 1, List.of(), System.currentTimeMillis()));

        // Execute aggregation
        var result = aggregator.aggregateDistributed(localViolations);

        // Should still return local violations
        assertNotNull(result);
        assertTrue(result.containsAll(localViolations));
    }

    @Test
    void testNullLocalViolationsThrowsException() {
        assertThrows(NullPointerException.class, () -> {
            aggregator.aggregateDistributed(null);
        });
    }

    @Test
    void testShutdownCleansUpResources() throws Exception {
        // Execute aggregation to initialize state
        var localViolations = List.of(createViolation(1, 2, 5, 7, 2, 0));

        when(mockExchange.exchangeViolations(any()))
            .thenReturn(new ViolationBatch<>(1, 0, 0, List.of(), System.currentTimeMillis()));

        aggregator.aggregateDistributed(localViolations);

        // Shutdown should not throw
        assertDoesNotThrow(() -> aggregator.shutdown());
    }

    /**
     * A partner that never answers is a timeout: the configured {@code timeoutMillis} bounds the exchange, the call is
     * interrupted, and it is not retried. The {@code @Timeout} is a hang guard, on its own thread so that an
     * aggregation that never returns fails the test.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aPartnerThatNeverAnswersTimesOut() throws Exception {
        var calls = new AtomicInteger();
        var interrupted = new CountDownLatch(1);
        ViolationExchange<MortonKey> silent = batch -> {
            calls.incrementAndGet();
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("never released");
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new IllegalStateException("interrupted", e);
            }
        };
        assertThrows(IllegalArgumentException.class,
                     () -> new DistributedViolationAggregator<>(0, 2, silent, 0));
        var bounded = new DistributedViolationAggregator<>(0, 2, silent, 100);
        var local = List.of(createViolation(1, 2, 5, 7, 2, 0));

        var result = bounded.aggregateDistributed(local);

        assertEquals(Set.copyOf(local), result, "the local violations survive the silent partner");
        assertTrue(result.partial(), "the result says it is partial");
        assertEquals(List.of(1), result.missingPartners());
        assertEquals(1, calls.get(), "a timeout is not retried");
        assertEquals(1L, bounded.getMetrics().get("timeouts"));
        assertEquals(1L, bounded.getMetrics().get("failedExchanges"));
        assertTrue(interrupted.await(30, TimeUnit.SECONDS), "the blocked call is interrupted, not left behind");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anInterruptedExchangeKeepsTheInterrupt() {
        ViolationExchange<MortonKey> silent = batch -> {
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("never released");
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted", e);
            }
        };
        var bounded = new DistributedViolationAggregator<>(0, 2, silent, 50_000);
        Thread.currentThread().interrupt();

        bounded.aggregateDistributed(List.of());

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
    }

    @Test
    void aResultSaysItIsPartialOnlyWhenAPartnerWasNotHeardFrom() {
        ViolationExchange<MortonKey> answering = batch -> new ViolationBatch<>(batch.responderRank(),
                                                                               batch.requesterRank(),
                                                                               batch.roundNumber(), List.of(), 0L);
        ViolationExchange<MortonKey> unconnected = batch -> null;

        var whole = new DistributedViolationAggregator<>(0, 2, answering).aggregateDistributed(List.of());
        var partial = new DistributedViolationAggregator<>(0, 4, unconnected).aggregateDistributed(List.of());

        assertFalse(whole.partial());
        assertEquals(List.of(), whole.missingPartners());
        assertTrue(partial.partial());
        assertEquals(List.of(1, 2), partial.missingPartners());
    }

    /**
     * Of 4 ranks, 2 and 3 cannot exchange. Rank 0 exchanges with 1 and 2 without trouble, and has 3's violations from
     * neither: rank 2's batch says so.
     */
    @Test
    void aGapOnTheWayMakesTheResultPartial() {
        var sentByTwo = new ArrayList<ViolationBatch<MortonKey>>();
        ViolationExchange<MortonKey> ofTwo = batch -> {
            if (batch.responderRank() == 3) {
                return null;
            }
            sentByTwo.add(batch);
            return new ViolationBatch<>(0, 2, batch.roundNumber(), List.of(), 0L);
        };
        new DistributedViolationAggregator<>(2, 4, ofTwo).aggregateDistributed(List.of());

        assertEquals(List.of(3), sentByTwo.getFirst().missingRanks(), "the batch says what its sender is short of");

        ViolationExchange<MortonKey> ofZero = batch -> batch.responderRank() == 2
                                                       ? new ViolationBatch<>(2, 0, batch.roundNumber(), List.of(), 0L,
                                                                              sentByTwo.getFirst().missingRanks())
                                                       : new ViolationBatch<>(1, 0, batch.roundNumber(), List.of(), 0L,
                                                                              List.of(0));
        var result = new DistributedViolationAggregator<>(0, 4, ofZero).aggregateDistributed(List.of());

        assertTrue(result.partial());
        // not rank 0 itself, whatever another rank says it did not hear
        assertEquals(List.of(3), result.missingPartners());
    }

    /** A rank a batch names that is none of the partitions is neither kept nor passed on. */
    @Test
    void aMissingRankThatIsNoPartitionIsDropped() {
        var sent = new ArrayList<ViolationBatch<MortonKey>>();
        ViolationExchange<MortonKey> exchange = batch -> {
            sent.add(batch);
            return new ViolationBatch<>(batch.responderRank(), batch.requesterRank(), batch.roundNumber(), List.of(),
                                        0L, List.of(-1, 3, 4, 70_000));
        };

        var result = new DistributedViolationAggregator<>(0, 4, exchange).aggregateDistributed(List.of());

        assertEquals(List.of(3), result.missingPartners());
        assertEquals(List.of(3), sent.getLast().missingRanks(), "what the next partner is told");
    }

    /** What is dropped is said, with why, at the first aggregation and then once a minute. */
    @Test
    void theRanksThatAreDroppedAreLoggedOnceAMinute() {
        var time = new TestClock(1_000L);
        ViolationExchange<MortonKey> exchange = batch -> new ViolationBatch<>(batch.responderRank(),
                                                                              batch.requesterRank(),
                                                                              batch.roundNumber(), List.of(), 0L,
                                                                              List.of(-1, 0, 3, 4));
        var logger = (Logger) LoggerFactory.getLogger(DistributedViolationAggregator.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var aggregator = new DistributedViolationAggregator<>(0, 4, exchange, 5_000, time);

            aggregator.aggregateDistributed(List.of());        // two partners, each naming the same ranks
            aggregator.aggregateDistributed(List.of());

            var lines = droppedRankLines(appender);
            assertEquals(2, lines.size(), "one line for each reason: " + lines);
            assertTrue(lines.get(0).contains("[-1, 4]") && lines.get(0).contains("none of the 4 partitions"),
                       lines.get(0));
            assertTrue(lines.get(1).contains("[0]") && lines.get(1).contains("this rank"), lines.get(1));

            time.advance(60_000);
            aggregator.aggregateDistributed(List.of());

            lines = droppedRankLines(appender);
            assertEquals(4, lines.size(), "one summary for each reason: " + lines);
            assertTrue(lines.get(2).contains("4 more failures since the last report")
                       && lines.get(2).contains("[-1, 4]"), lines.get(2));
            assertTrue(lines.get(3).contains("4 more since the last report") && lines.get(3).contains("this rank"),
                       lines.get(3));
            // a rank that names this one is expected: neither its line nor its summary calls that a failure
            assertFalse(lines.get(1).contains("fail") || lines.get(3).contains("fail"), lines.toString());
            assertTrue(appender.list.stream().noneMatch(e -> e.getLevel() == Level.ERROR), appender.list.toString());
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** A line names no more than sixteen of the ranks it drops, however many a partner sends. */
    @Test
    void aLineOfDroppedRanksNamesNoMoreThanSixteen() {
        var named = IntStream.range(4, 24).boxed().toList();
        ViolationExchange<MortonKey> exchange = batch -> new ViolationBatch<>(batch.responderRank(),
                                                                              batch.requesterRank(),
                                                                              batch.roundNumber(), List.of(), 0L,
                                                                              named);
        var logger = (Logger) LoggerFactory.getLogger(DistributedViolationAggregator.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            new DistributedViolationAggregator<>(0, 4, exchange).aggregateDistributed(List.of());

            var lines = droppedRankLines(appender);
            assertEquals(1, lines.size(), lines.toString());
            assertTrue(lines.getFirst().contains("18, 19] and 4 more"), lines.getFirst());
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static List<String> droppedRankLines(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                            .filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage)
                            .filter(line -> line.contains("Dropped"))
                            .toList();
    }

    /**
     * Helper to create a domain BalanceViolation for testing (level-0 Morton keys, levelDiff > 1).
     */
    private TwoOneBalanceChecker.BalanceViolation<MortonKey> createViolation(long localKeyId, long ghostKeyId,
                                                                             int localLevel, int ghostLevel,
                                                                             int levelDiff, int sourceRank) {
        return new TwoOneBalanceChecker.BalanceViolation<>(
            new MortonKey(localKeyId, (byte) 0),
            new MortonKey(ghostKeyId, (byte) 0),
            localLevel, ghostLevel, levelDiff, sourceRank);
    }
}
