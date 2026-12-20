package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-onv6v: in the demo's move the accountant agrees, the record is taken from the source, and the
 * destination refuses it because it already holds the id (planted here through the store, in the middle of the
 * move). The record goes back into the source as it was, and the accountant follows it: the entity does not
 * vanish and the accountant does not name a bubble that lacks its record.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridDuplicateIdTest {

    /** The small configuration with the topology check pushed out of the run, so only entity moves happen. */
    private static final PredatorPreyGridSimulation.Config NO_TOPOLOGY =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 0.05f, 20, 6, 40, 16, 1_000_000, 20, 1);

    @Test
    void aMoveWhoseDestinationAlreadyHoldsTheId_keepsTheRecordInTheSourceAndTheAccountantFollows() {
        var accountant = new PlantingAccountant();
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            int entities = sim.probe().accountantTotal();

            for (int tick = 0; tick < 150 && accountant.entityId == null; tick++) {
                sim.tick();
            }

            assertNotNull(accountant.entityId, "the run must include a move, or the test shows nothing");
            var id = accountant.entityId.toString();
            var from = sim.grid().getBubbleById(accountant.from);
            var to = sim.grid().getBubbleById(accountant.to);
            var inFrom = from.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
            assertNotNull(inFrom, "the record is back in the source");
            assertEquals(accountant.before, inFrom, "whole: position, velocity, type and sensing radius as they were");
            assertEquals(1, to.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).count(),
                         "the destination still holds the copy that was planted");
            assertEquals(accountant.from, accountant.getLocationOfEntity(accountant.entityId),
                         "the accountant names the bubble that holds the record");

            var probe = sim.probe();
            assertEquals(entities, probe.accountantTotal());
            assertEquals(entities + 1, probe.bubbleSideTotal(), "the only extra record is the planted copy");
            assertEquals(entities, probe.distinctIds(), "no entity was lost");
            assertTrue(probe.accountantValid());
        }
    }

    /**
     * A duplicate that persists is refused again on every tick. Every refusal is logged at error, but the stack
     * trace only the first time for each entity id; later ones are one line.
     */
    @Test
    void aPersistentDuplicate_logsTheStackTraceOncePerEntityAndOneLineAfter() {
        var accountant = new PlantingAccountant();
        accountant.plantEveryMove = true;
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            for (int tick = 0; tick < 100; tick++) {
                sim.tick();
            }
            var traces = new HashMap<String, Integer>();
            var lines = new HashMap<String, Integer>();
            for (var event : appender.list) {
                if (event.getLevel() != Level.ERROR || !event.getFormattedMessage().contains("it already holds that id")) {
                    continue;
                }
                var id = event.getArgumentArray()[1].toString();
                lines.merge(id, 1, Integer::sum);
                if (event.getThrowableProxy() != null) {
                    traces.merge(id, 1, Integer::sum);
                }
            }
            assertFalse(lines.isEmpty(), "the run must include refused moves, or the test shows nothing");
            assertTrue(lines.values().stream().anyMatch(n -> n > 1), "some entity must be refused more than once");
            for (var id : lines.keySet()) {
                assertEquals(1, traces.getOrDefault(id, 0), "one stack trace for entity " + id);
            }
            assertTrue(sim.probe().distinctIds() == sim.probe().accountantTotal(), "no entity was lost");
        } finally {
            logger.detachAppender(appender);
        }
    }

    /**
     * The record is back in the source but the accountant fails when asked to follow it: the log says so, and does not say the
     * record was dropped (it was not).
     */
    @Test
    void anAccountantFailureAfterASuccessfulPutBack_isLoggedAsThatAndTheRecordIsNotDropped() {
        var accountant = new PlantingAccountant();
        accountant.failMoveBack = true;
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            for (int tick = 0; tick < 150 && accountant.entityId == null; tick++) {
                sim.tick();
            }
            assertNotNull(accountant.entityId, "the run must include a move, or the test shows nothing");
            var id = accountant.entityId.toString();
            assertTrue(accountant.moveBackFailures > 0, "the accountant was asked to follow the record back");
            var messages = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage)
                                         .toList();
            assertTrue(messages.stream().anyMatch(m -> m.contains(id) && m.contains("is back in bubble")
                                                       && m.contains("accountant failed")), "the accountant failure is logged: " + messages);
            assertTrue(messages.stream().noneMatch(m -> m.contains("is dropped")), "no record was dropped: " + messages);
            assertTrue(sim.grid().getBubbleById(accountant.from).hasEntity(id), "the record is in the source");
        } finally {
            logger.detachAppender(appender);
        }
    }

    /**
     * A refusal's log keys are forgotten when a later move of the entity succeeds, so the set does not grow for the life of
     * the run and a new refusal of that entity logs its stack trace again.
     */
    @Test
    void aSuccessfulMoveClearsTheEntitysRefusalKeys() {
        var accountant = new PlantingAccountant();
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            for (int tick = 0; tick < 150 && accountant.entityId == null; tick++) {
                sim.tick();
            }
            assertNotNull(accountant.entityId, "the run must include a move, or the test shows nothing");
            assertEquals(1, sim.refusalKeysHeld(), "the refusal is held");
            // The planted copy goes: the entity's next move to that bubble, or any bubble, is no longer refused.
            sim.grid().getBubbleById(accountant.to).takeRecord(accountant.entityId.toString());
            for (int tick = 0; tick < 2_000 && sim.refusalKeysHeld() > 0; tick++) {
                sim.tick();
            }
            assertEquals(0, sim.refusalKeysHeld(), "the entity moved again and its keys were cleared");
        }
    }

    /**
     * Acts at the moment the refusal is logged, which is between the owner's refusal and the put-back into the source: puts a
     * record of the id into the source, so the put-back finds the id already there and fails. With {@code removeOwnerCopy} it
     * also takes the planted copy out of the owner, so the owner holds nothing when the put-back's failure is handled. This is
     * the seam: no production code is changed.
     */
    private static final class PutBackBreaker extends ch.qos.logback.core.AppenderBase<ILoggingEvent> {
        final PlantingAccountant accountant;
        final boolean removeOwnerCopy;
        boolean fired;

        PutBackBreaker(PlantingAccountant accountant, boolean removeOwnerCopy) {
            this.accountant = accountant;
            this.removeOwnerCopy = removeOwnerCopy;
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (fired || event.getLevel() != Level.ERROR || !event.getFormattedMessage().contains("it already holds that id")) {
                return;
            }
            fired = true;
            var id = accountant.entityId.toString();
            var from = accountant.grid.getBubbleById(accountant.from);
            var to = accountant.grid.getBubbleById(accountant.to);
            if (removeOwnerCopy) {
                to.takeRecord(id);
            }
            from.putRecord(accountant.before);
        }
    }

    private static List<String> errors(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage).toList();
    }

    /**
     * The source will not take its record back and the owner holds no copy: the record is held by no bubble. That is logged and
     * rethrown, with the owner's refusal suppressed on it, and not dropped quietly.
     */
    @Test
    void aFailedPutBackWithNoCopyInTheOwnerIsLoggedAndRethrown() {
        var accountant = new PlantingAccountant();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var seen = new ListAppender<ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        var breaker = new PutBackBreaker(accountant, true);
        breaker.start();
        logger.addAppender(breaker);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            RuntimeException thrown = null;
            try {
                for (int tick = 0; tick < 150 && thrown == null; tick++) {
                    sim.tick();
                }
            } catch (RuntimeException e) {
                thrown = e;
            }
            assertNotNull(thrown, "the failure reaches the caller");
            assertTrue(breaker.fired, "the put-back was broken");
            assertTrue(thrown.getMessage().contains("already in this store"), "the put-back's own failure: " + thrown);
            assertTrue(java.util.Arrays.stream(thrown.getSuppressed())
                                       .anyMatch(x -> x instanceof IllegalStateException && x.getMessage().contains("already in this store")),
                       "the owner's refusal is suppressed on it");
            var id = accountant.entityId.toString();
            assertTrue(errors(seen).stream().anyMatch(m -> m.contains(id) && m.contains("is held by no bubble")), errors(seen).toString());
            assertTrue(errors(seen).stream().noneMatch(m -> m.contains("is dropped")), "not reported as a drop: " + errors(seen));
        } finally {
            logger.detachAppender(breaker);
            logger.detachAppender(seen);
        }
    }

    /**
     * The source will not take its record back but the owner holds a copy: the record is dropped, logged in full, and nothing
     * is thrown; the owner's copy is the one record that is left. Later, a successful move of the entity clears the refusal keys
     * of both log lines, the {@code refused:} one and the {@code putback:} one.
     */
    @Test
    void aFailedPutBackWithACopyInTheOwnerIsDroppedAndTheKeysClearOnALaterMove() {
        var accountant = new PlantingAccountant();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var seen = new ListAppender<ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        var breaker = new PutBackBreaker(accountant, false);
        breaker.start();
        logger.addAppender(breaker);
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            for (int tick = 0; tick < 150 && !breaker.fired; tick++) {
                sim.tick();   // nothing is thrown
            }
            assertTrue(breaker.fired, "the put-back was broken");
            var id = accountant.entityId.toString();
            assertTrue(errors(seen).stream().anyMatch(m -> m.contains(id) && m.contains("is dropped")), errors(seen).toString());
            assertTrue(errors(seen).stream().noneMatch(m -> m.contains("is held by no bubble")), errors(seen).toString());
            assertTrue(sim.grid().getBubbleById(accountant.to).hasEntity(id), "the owner's copy is the record that is left");
            assertEquals(2, sim.refusalKeysHeld(), "the refused: and putback: keys are held");

            // The entity is the owner's now. The record the breaker put into the source is removed, so the run is as a real
            // drop would leave it; the entity's next successful move to another leaf clears both keys.
            sim.grid().getBubbleById(accountant.from).takeRecord(id);
            for (int tick = 0; tick < 2_000 && sim.refusalKeysHeld() > 0; tick++) {
                sim.tick();
            }
            assertEquals(0, sim.refusalKeysHeld(), "both keys were cleared by a later move");
        } finally {
            logger.detachAppender(breaker);
            logger.detachAppender(seen);
        }
    }

    /** On its first move, puts a copy of the entity's record into the destination bubble, then agrees to the move. */
    private static final class PlantingAccountant extends EntityAccountant {
        TetreeBubbleGrid grid;
        UUID entityId;
        UUID from;
        UUID to;
        EnhancedBubble.EntityRecord before;
        /** Plants a copy in the destination on every move, wherever it lacks one. */
        boolean plantEveryMove;
        /** Throws when asked to move the planted entity back from the destination to the source. */
        boolean failMoveBack;
        int moveBackFailures;

        @Override
        public boolean moveBetweenBubbles(UUID entity, UUID fromBubble, UUID toBubble) {
            if (failMoveBack && entity.equals(entityId) && fromBubble.equals(to) && toBubble.equals(from)) {
                moveBackFailures++;
                throw new IllegalStateException("the accountant fails the move back");
            }
            if (plantEveryMove && grid != null && grid.getBubbleById(fromBubble) != null
                && grid.getBubbleById(toBubble) != null && !grid.getBubbleById(toBubble).getEntities().contains(entity.toString())
                && grid.getBubbleById(fromBubble).getEntities().contains(entity.toString())) {
                grid.getBubbleById(toBubble).putRecord(grid.getBubbleById(fromBubble).getAllEntityRecords().stream()
                                                           .filter(r -> r.id().equals(entity.toString())).findFirst().orElseThrow());
                return super.moveBetweenBubbles(entity, fromBubble, toBubble);
            }
            if (grid != null && entityId == null && !plantEveryMove) {
                entityId = entity;
                from = fromBubble;
                to = toBubble;
                before = grid.getBubbleById(fromBubble).getAllEntityRecords().stream()
                             .filter(r -> r.id().equals(entity.toString())).findFirst().orElseThrow();
                grid.getBubbleById(toBubble).putRecord(before);
                return super.moveBetweenBubbles(entity, fromBubble, toBubble);
            }
            return super.moveBetweenBubbles(entity, fromBubble, toBubble);
        }
    }
}
