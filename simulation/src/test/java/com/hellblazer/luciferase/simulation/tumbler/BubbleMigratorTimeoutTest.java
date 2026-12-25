/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.tumbler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.simulation.persistence.PersistenceManager;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * The migration timeout and the commit exclude each other: a migration reported as timed out never commits, and one
 * that has started to commit is not reported as timed out. The deadline is fired by the test, not by a clock.
 */
@Timeout(60)
class BubbleMigratorTimeoutTest {

    private static final List<String> IDS = List.of("6e0b9a52-7a53-4b7e-9d0a-2f6c1b0b0001",
                                                    "6e0b9a52-7a53-4b7e-9d0a-2f6c1b0b0002");

    @TempDir
    Path walDir;

    private final SpatialTumbler tumbler = new SpatialTumbler((byte) 5, 16.0);
    private final BubbleMigrator migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(1), Duration.ZERO, 4);
    private final LinkedBlockingQueue<Runnable> deadlines = new LinkedBlockingQueue<>();

    private final Bubble source = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
    private final Bubble target = spy(new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class)));

    BubbleMigratorTimeoutTest() {
        migrator.setDeadlineExecutor(timeout -> deadlines::add);
        migrator.setNeighborAckTimeout(Duration.ofSeconds(30));
        migrator.setBubbleTransferFactory((server, bubble) -> target);
        var x = 1f;
        for (var id : IDS) {
            source.addEntity(id, new Point3f(x++, 1f, 1f), "content");
        }
    }

    @AfterEach
    void close() {
        migrator.shutdown();
        source.close();
        target.close();
    }

    @Test
    void aTimedOutMigrationDoesNotCommitAndKeepsItsSlotUntilTheWorkerStops() throws Exception {
        var waiting = new CountDownLatch(1);
        var ack = new CompletableFuture<Void>();
        doAnswer(invocation -> {
            waiting.countDown();
            return ack;
        }).when(target).broadcastMoveAsync();
        try (var pm = new PersistenceManager(UUID.randomUUID(), walDir)) {
            migrator.setPersistenceManager(pm);
            var migration = migrator.migrate(source, UUID.randomUUID(), UUID.randomUUID());
            assertTrue(waiting.await(30, TimeUnit.SECONDS));
            assertEquals(BubbleMigrator.Waited.RUNNING, migrator.awaitOutcome(migration, Duration.ofMillis(10)));
            var cancelled = new CompletableFuture<BubbleMigrator.MigrationResult>();
            cancelled.cancel(false);
            assertEquals(BubbleMigrator.Waited.FINISHED, migrator.awaitOutcome(cancelled, Duration.ZERO));

            deadlines.take().run();
            assertEquals(BubbleMigrator.Waited.FINISHED, migrator.awaitOutcome(migration, Duration.ofMillis(10)));

            var result = migration.get(30, TimeUnit.SECONDS);
            assertFalse(result.success(), result.message());
            assertTrue(result.message().contains("timed out"), result.message());
            assertEquals(1, migrator.inFlightCount(), "the worker is still waiting for its neighbours");
            var again = migrator.migrate(source, UUID.randomUUID(), UUID.randomUUID()).get(30, TimeUnit.SECONDS);
            assertEquals("Already migrating", again.message());

            ack.complete(null);                                   // the neighbours answer after the deadline
            assertTrue(migrator.shutdownGracefully(Duration.ofSeconds(30)));

            assertEquals(0, migrator.inFlightCount());
            assertEquals(IDS.size(), source.entityCount(), "the source keeps every entity");
            assertEquals(0, target.entityCount());
            assertEquals(List.of("ENTITY_DEPARTURE", "ENTITY_DEPARTURE", "MIGRATION_ABORT"), types(pm));
        }
    }

    @Test
    void aDeadlineThatThrowsIsLogged() throws Exception {
        var waiting = new CountDownLatch(1);
        var ack = new CompletableFuture<Void>();
        doAnswer(invocation -> {
            waiting.countDown();
            return ack;
        }).when(target).broadcastMoveAsync();
        var logger = (Logger) LoggerFactory.getLogger(BubbleMigrator.class);
        var appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (event.getFormattedMessage().contains("it will not commit")) {
                    throw new InternalError("injected");      // logback lets an Error out of the logging call
                }
            }
        };
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var result = migrator.migrate(source, UUID.randomUUID(), UUID.randomUUID());
            assertTrue(waiting.await(30, TimeUnit.SECONDS));

            assertThrows(InternalError.class, deadlines.take()::run);
            assertTrue(result.isDone(), "it will not commit, so the caller is told now");
            assertFalse(result.join().success(), result.join().toString());

            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertTrue(errors.get(0).getFormattedMessage().startsWith("Deadline of the migration of bubble "),
                       errors.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
            ack.complete(null);
            assertTrue(migrator.shutdownGracefully(Duration.ofSeconds(30)));
        }
    }

    @Test
    void aDeadlineThatPassesDuringTheCommitDoesNotReportAFailure() throws Exception {
        var committing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pm = new PersistenceManager(UUID.randomUUID(), walDir) {
            @Override
            public void logMigrationCommit(Collection<UUID> entityIds) throws IOException {
                committing.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                super.logMigrationCommit(entityIds);
            }
        }) {
            migrator.setPersistenceManager(pm);
            var migration = migrator.migrate(source, UUID.randomUUID(), UUID.randomUUID());
            assertTrue(committing.await(30, TimeUnit.SECONDS));

            deadlines.take().run();

            assertFalse(migration.isDone(), "the move is being committed: it has not failed");
            assertEquals(BubbleMigrator.Waited.COMMIT_IN_PROGRESS,
                         migrator.awaitOutcome(migration, Duration.ofMillis(10)));
            assertFalse(migration.isDone(), "a caller that gives up waiting changes nothing");
            release.countDown();
            assertEquals(BubbleMigrator.Waited.FINISHED, migrator.awaitOutcome(migration, Duration.ofSeconds(30)));
            var result = migration.get(30, TimeUnit.SECONDS);
            assertTrue(result.success(), result.message());
            assertEquals(IDS.size(), target.entityCount());
            assertEquals(List.of("ENTITY_DEPARTURE", "ENTITY_DEPARTURE", "MIGRATION_COMMIT"), types(pm));
        }
    }

    private static List<Object> types(PersistenceManager pm) throws IOException {
        return pm.recover().events().stream().map(event -> event.get("type")).toList();
    }
}
