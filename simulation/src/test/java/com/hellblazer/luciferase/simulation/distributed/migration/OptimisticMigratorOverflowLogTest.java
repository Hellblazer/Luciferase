package com.hellblazer.luciferase.simulation.distributed.migration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A deferred queue that stays full drops one event for every update. It logs when the drops start, a count at most once
 * a minute while they go on, and the total when the queue is taken away; never once per update.
 */
class OptimisticMigratorOverflowLogTest {

    private static final float[] POSITION = { 1, 2, 3 };
    private static final float[] VELOCITY = { 1, 0, 0 };

    private final TestClock             clock    = new TestClock(1_000L);
    private final OptimisticMigratorImpl migrator = new OptimisticMigratorImpl(clock);
    private final UUID                  entity   = new UUID(0L, 1L);

    private Logger                      logger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void capture() {
        logger = (Logger) LoggerFactory.getLogger(OptimisticMigratorImpl.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        migrator.initiateOptimisticMigration(entity, new UUID(0L, 2L));
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void anOverflowEpisodeLogsWhenItStartsAndWhenItClears() {
        queue(1_000);

        assertEquals(1, lines("approaching limit").size(), lines("").toString());
        assertEquals(1, lines("overflow started").size(), lines("").toString());
        assertEquals(2, atOrAbove(Level.WARN), "one line per condition, not one per update");

        migrator.flushDeferredUpdates(entity);

        var cleared = lines("overflow cleared");
        assertEquals(1, cleared.size(), lines("").toString());
        assertTrue(cleared.getFirst().contains("900 events dropped"), cleared.getFirst());
    }

    @Test
    void theDropCountIsReportedAtMostOnceAMinute() {
        queue(101);                 // the first drop, at t0
        queue(10);
        clock.advance(59_999);
        queue(10);
        assertEquals(0, lines("still overflowing").size(), "under a minute: " + lines(""));

        clock.advance(1);
        queue(10);
        var reports = lines("still overflowing");
        assertEquals(1, reports.size(), lines("").toString());
        assertTrue(reports.getFirst().contains("22 events dropped"), reports.getFirst());

        clock.advance(60_000);
        queue(1);
        assertEquals(2, lines("still overflowing").size(), lines("").toString());
    }

    @Test
    void everyEndingClearsTheEpisodeAndTheNextOneStartsAgain() {
        queue(101);
        migrator.discardDeferredUpdates(entity);
        assertEquals(1, lines("overflow cleared").size(), "discard: " + lines(""));

        migrator.initiateOptimisticMigration(entity, new UUID(0L, 2L));
        queue(101);
        migrator.rollbackMigration(entity, "view_change");
        assertEquals(2, lines("overflow cleared").size(), "rollback: " + lines(""));

        migrator.initiateOptimisticMigration(entity, new UUID(0L, 2L));
        queue(101);
        migrator.clearAllDeferred();
        assertEquals(3, lines("overflow cleared").size(), "clear all: " + lines(""));
        assertEquals(3, lines("overflow started").size(), lines("").toString());
    }

    @Test
    void aQueueThatNeverOverflowsWarnsOfNothing() {
        queue(95);
        migrator.flushDeferredUpdates(entity);

        assertEquals(0, atOrAbove(Level.WARN), lines("").toString());
        assertEquals(0, lines("overflow").size(), lines("").toString());
    }

    @Test
    @Timeout(60)
    void concurrentOverflowAccountsForEveryUpdate() throws InterruptedException {
        var threads = 8;
        var updates = 2_000;
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        for (var t = 0; t < threads; t++) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    start.await();
                    queue(updates);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "writers finished");
        assertEquals(100, migrator.getDeferredQueueSize(entity));
        migrator.discardDeferredUpdates(entity);

        var cleared = lines("overflow cleared");
        assertEquals(1, cleared.size(), "one episode: " + cleared);
        assertTrue(cleared.getFirst().contains((threads * updates - 100) + " events dropped"), cleared.getFirst());
    }

    private void queue(int count) {
        for (var i = 0; i < count; i++) {
            migrator.queueDeferredUpdate(entity, POSITION, VELOCITY);
        }
    }

    private List<String> lines(String containing) {
        return new ArrayList<>(appender.list).stream()
                                             .map(ILoggingEvent::getFormattedMessage)
                                             .filter(m -> m.contains(containing))
                                             .toList();
    }

    private long atOrAbove(Level level) {
        return new ArrayList<>(appender.list).stream().filter(e -> e.getLevel().isGreaterOrEqual(level)).count();
    }
}
