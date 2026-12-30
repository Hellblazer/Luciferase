// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.distributed.migration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A migration still answers its caller, and releases the entity, when a step that allocates throws as it ends.
 * <p>
 * A test cannot exhaust memory or stack on purpose. The {@code AssertionError} injected here stands in for the
 * {@code OutOfMemoryError} or {@code StackOverflowError} that building a result, counting a refusal or logging could
 * throw then: each test shows what happens when that one step throws, not that the whole path survives an exhausted
 * heap. Where the result cannot be built, the test asserts that the caller holds the very instance made before the
 * migration ran, so completing built no result.
 */
@Timeout(60)
class CrossProcessMigrationUnbuildableResultTest {

    private static final String ENTITY = "unbuildable-result";

    private final AtomicReference<CrossProcessMigration.CrossProcessMigrationEntity> started    = new AtomicReference<>();
    private final AtomicInteger                                                      starts     = new AtomicInteger();
    private final AtomicReference<EventEnds>                                         ends       = new AtomicReference<>();

    private TestClock             clock;
    private CrossProcessMigration migration;
    private MigrationMetrics      metrics;
    private ClockedBubble         source;
    private ClockedBubble         destination;

    @BeforeEach
    void setUp() {
        clock = new TestClock(10_000_000L);
        source = new ClockedBubble(clock);
        destination = new ClockedBubble(clock);
        source.put(ENTITY);
        coordinator(new IdempotencyStore(60_000L), new MigrationMetrics(), MigrationConfig.defaults());
    }

    @AfterEach
    void tearDown() {
        migration.stop();
    }

    @Test
    void aSuccessWhoseResultCannotBeBuiltIsReportedAsASuccess() throws Exception {
        failTheResult();

        var result = answerTo(UUID.randomUUID());

        assertSame(started.get().unbuiltSuccess, result, "the result made before the migration ran");
        assertTrue(result.success());
        assertEquals(destination.getBubbleId(), result.destProcessId());
        assertNull(result.latencyMs(), "not known when the result was made");
        assertNull(result.reason());
        assertEntityAt(destination, source);
        assertEndedWithTheError();
    }

    @Test
    void aRepeatOfASuccessWhoseResultCouldNotBeBuiltDoesNotMigrateAgain() throws Exception {
        failTheResult();
        var id = UUID.randomUUID();
        var first = answerTo(id);
        assertEndedWithTheError();

        var repeat = answerTo(id);

        assertSame(first, repeat);
        assertEquals(1, starts.get(), "the repeat starts no migration");
        assertEquals(1, destination.addCalls.get());
        assertEntityAt(destination, source);
    }

    @Test
    void aFailureWhoseResultCannotBeBuiltIsReportedAsAFailure() throws Exception {
        destination.rejectAdds = true;
        failTheResult();

        var result = answerTo(UUID.randomUUID());

        assertSame(started.get().unbuiltFailure, result, "the result made before the migration ran");
        assertFalse(result.success());
        assertEquals("INTERNAL_ERROR", result.reason());
        assertEntityAt(source, destination);
        assertEndedWithTheError();
    }

    @Test
    void anErrorWhileRefusingForAHeldLockStillAnswers() throws Exception {
        failTheRefusal();

        try (var hold = migration.tryHold(ENTITY)) {
            assertNotNull(hold);

            var result = answerTo(UUID.randomUUID());

            assertSame(started.get().unbuiltFailure, result, "the result made before the migration ran");
            assertEquals("INTERNAL_ERROR", result.reason());
            assertTheErrorLeftTheEvent();
        }
        assertEntityAt(source, destination);
        assertEquals(0, destination.addCalls.get());
        assertFalse(migration.isEntityLocked(ENTITY));
    }

    @Test
    void theCallerIsAnsweredWhenRecordingTheOutcomeThrowsAndSoDoesLoggingThat() throws Exception {
        migration.stop();
        var unrecordable = new IdempotencyStore(60_000L) {
            @Override
            public void completeRequest(UUID requestId, CompletableFuture<MigrationResult> future,
                                        MigrationResult result) {
                throw new AssertionError("injected: the outcome cannot be recorded");
            }
        };
        coordinator(unrecordable, new MigrationMetrics(), MigrationConfig.defaults());
        var thrown = new CountDownLatch(1);
        try (var unloggable = throwingOnLog("Could not record the outcome", thrown)) {
            var result = answerTo(UUID.randomUUID());

            assertTrue(result.success(), result.reason());
            assertTrue(thrown.await(30, TimeUnit.SECONDS), "the log call threw");
            assertEntityAt(destination, source);
        }
    }

    @Test
    void theRefusalIsAnsweredBeforeItsFailureIsLogged() throws Exception {
        failTheRefusal();
        var thrown = new CountDownLatch(1);
        try (var unloggable = throwingOnLog("Migration of entity {} failed while waiting", thrown);
             var hold = migration.tryHold(ENTITY)) {
            assertNotNull(hold);

            var result = answerTo(UUID.randomUUID());

            assertSame(started.get().unbuiltFailure, result, "answered although the log call after it throws");
            assertTrue(thrown.await(30, TimeUnit.SECONDS), "the log call threw");
        }
        assertEntityAt(source, destination);
    }

    @Test
    void anErrorWhileCountingAMigrationStoppedBeforeItRanStillAnswers() throws Exception {
        migration.stop();
        coordinator(new IdempotencyStore(60_000L), uncountableFailures(), MigrationConfig.defaults());
        migration.setEntityStarterForTesting(entity -> {
        });  // accepted and never started
        var future = migration.migrate(UUID.randomUUID(), ENTITY, source, destination);

        assertThrows(AssertionError.class, migration::stop, "the Error still reaches the caller of stop()");

        var result = future.get(30, TimeUnit.SECONDS);
        assertFalse(result.success());
        assertEquals("COORDINATOR_STOPPED", result.reason());
        assertEntityAt(source, destination);
    }

    @Test
    void anErrorWhileCountingAFailedStartStillAnswersARepeatThatJoinedIt() throws Exception {
        migration.stop();
        coordinator(new IdempotencyStore(60_000L), uncountableFailures(), MigrationConfig.defaults());
        var id = UUID.randomUUID();
        var joined = new AtomicReference<CompletableFuture<MigrationResult>>();
        migration.setEntityStarterForTesting(entity -> {
            joined.set(migration.migrate(id, ENTITY, source, destination));
            throw new AssertionError("injected: the start fails");
        });

        assertThrows(AssertionError.class, () -> migration.migrate(id, ENTITY, source, destination));

        var failed = assertThrows(ExecutionException.class, () -> joined.get().get(30, TimeUnit.SECONDS));
        assertEquals("injected: the start fails", failed.getCause().getMessage());
        assertEntityAt(source, destination);
    }

    /** A coordinator whose refusal of a held entity throws, with the start watched. */
    private void failTheRefusal() {
        migration.stop();
        var refusalFails = new MigrationMetrics() {
            @Override
            public void recordAlreadyMigrating() {
                throw new AssertionError("injected: the refusal cannot be counted");
            }
        };
        coordinator(new IdempotencyStore(60_000L), refusalFails, new MigrationConfig(100L, 300L, 1_000_000L, 1));
        watchTheStart();
    }

    private static MigrationMetrics uncountableFailures() {
        return new MigrationMetrics() {
            @Override
            public void recordFailure(String reason) {
                throw new AssertionError("injected: the failure cannot be counted");
            }
        };
    }

    /**
     * Make the coordinator's log call for a message starting with {@code prefix} throw, until closed. Logback passes an
     * {@code Error} from an appender on to the caller of the log method.
     */
    private static Unloggable throwingOnLog(String prefix, CountDownLatch thrown) {
        var logger = (Logger) LoggerFactory.getLogger(CrossProcessMigration.class);
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getMessage().startsWith(prefix)) {
                    thrown.countDown();
                    throw new AssertionError("injected: the failure cannot be logged");
                }
            }
        };
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
        return () -> logger.detachAppender(appender);
    }

    private interface Unloggable extends AutoCloseable {
        @Override
        void close();
    }

    private void coordinator(IdempotencyStore store, MigrationMetrics with, MigrationConfig config) {
        metrics = with;
        migration = new CrossProcessMigration(store, metrics, config);
        migration.setClock(clock);
    }

    private MigrationResult answerTo(UUID requestId) throws Exception {
        return migration.migrate(requestId, ENTITY, source, destination).get(30, TimeUnit.SECONDS);
    }

    /** Count the starts, keep the entity, and see what leaves its event. */
    private void watchTheStart() {
        watchTheStart(entity -> {
        });
    }

    private void failTheResult() {
        watchTheStart(entity -> entity.beforeResult = () -> {
            throw new AssertionError("injected: the result cannot be built");
        });
    }

    private void watchTheStart(Consumer<CrossProcessMigration.CrossProcessMigrationEntity> beforeTheStart) {
        migration.setEntityStarterForTesting(entity -> {
            starts.incrementAndGet();
            started.set(entity);
            ends.set(EventEnds.of(Kairos.getController()));  // the migration's controller, before its one event
            beforeTheStart.accept(entity);
            entity.startMigration();
        });
    }

    private void assertEntityAt(ClockedBubble holder, ClockedBubble other) {
        assertTrue(holder.holds(ENTITY), "the entity is where this outcome leaves it");
        assertFalse(other.holds(ENTITY), "and only there");
    }

    private void assertTheErrorLeftTheEvent() throws InterruptedException {
        ends.get().await();
        assertEquals(List.of(AssertionError.class), ends.get().failures().stream().map(Object::getClass).toList(),
                     "the Error still leaves the migration's event");
    }

    private void assertEndedWithTheError() throws InterruptedException {
        assertTheErrorLeftTheEvent();
        assertFalse(migration.isEntityLocked(ENTITY), "the entity's lock is released");
        assertEquals(0, metrics.getConcurrentMigrations(), "the migration is no longer counted as running");
    }
}
