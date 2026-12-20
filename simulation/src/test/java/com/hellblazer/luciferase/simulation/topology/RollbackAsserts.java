package com.hellblazer.luciferase.simulation.topology;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the tests of a rolled-back split check after a record was declared lost (Luciferase-fy4fu): the grid is a
 * clean partition, and the lost record is in the error log of {@link TopologyExecutor}.
 */
final class RollbackAsserts {

    private RollbackAsserts() {
    }

    /** The ids of the bubbles the grid holds now. */
    static Set<UUID> bubbleIds(TetreeBubbleGrid grid) {
        return grid.getAllBubbles().stream().map(EnhancedBubble::id).collect(Collectors.toSet());
    }

    /**
     * The grid holds exactly the bubbles it held before (the restored source and no child of it), every entity record
     * is held by one bubble, the accountant names that bubble for it, and the accountant names no bubble that is not
     * in the grid and no entity that no bubble holds.
     */
    static void assertPartition(TetreeBubbleGrid grid, EntityAccountant accountant, Set<UUID> bubbleIdsBefore) {
        var ids = bubbleIds(grid);
        assertEquals(bubbleIdsBefore, ids, "the grid is the bubbles it had: the restored source and no child of it");
        var holder = new HashMap<String, UUID>();
        for (var bubble : grid.getAllBubbles()) {
            for (var record : bubble.getAllEntityRecords()) {
                assertNull(holder.put(record.id(), bubble.id()), "the record of " + record.id() + " is held twice");
            }
        }
        holder.forEach((id, bubbleId) -> assertEquals(bubbleId, accountant.getLocationOfEntity(UUID.fromString(id)),
                                                      "the accountant names the bubble that holds " + id));
        accountant.getDistribution().forEach((accounted, count) -> {
            if (count > 0) {
                assertTrue(ids.contains(accounted), "the accountant names bubble " + accounted + " for " + count
                                                     + " entities, and it is not in the grid");
            }
        });
        assertEquals(holder.size(), accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum(),
                     "the accountant holds an entity that no bubble holds, or the reverse");
        assertTrue(accountant.validate().success(), "the accountant is consistent");
    }

    /**
     * The accountant keeps no entry, empty or not, for a bubble that is not in the grid. {@link #assertPartition} looks
     * only at entries that hold entities, so a missing purge needs this assertion.
     */
    static void assertPurged(TetreeBubbleGrid grid, EntityAccountant accountant) {
        var ids = bubbleIds(grid);
        accountant.getDistribution().forEach((bubble, count) -> assertTrue(
            ids.contains(bubble), "the accountant keeps an entry (" + count + " entities) for bubble " + bubble
                                  + ", which is not in the grid"));
    }

    /** Collects the log events of {@link TopologyExecutor} until it is closed. */
    static final class ExecutorLog implements AutoCloseable {
        private final Logger logger;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        ExecutorLog() {
            this(TopologyExecutor.class);
        }

        /** Collects the events of the named class's logger (the splitter and merger declare their own losses). */
        ExecutorLog(Class<?> source) {
            logger = (Logger) LoggerFactory.getLogger(source);
            appender.start();
            logger.addAppender(appender);
        }

        /** True if an error event contains every one of the texts. */
        boolean hasError(String... texts) {
            return appender.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                                                        && java.util.Arrays.stream(texts)
                                                                           .allMatch(e.getFormattedMessage()::contains));
        }

        /** True if an error event says the record of the entity is declared lost and carries the whole record. */
        boolean declaredLost(String entityId, String recordText) {
            return appender.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                                                        && e.getFormattedMessage().contains(entityId)
                                                        && e.getFormattedMessage().contains("LOST")
                                                        && e.getFormattedMessage().contains(recordText));
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
        }
    }
}
