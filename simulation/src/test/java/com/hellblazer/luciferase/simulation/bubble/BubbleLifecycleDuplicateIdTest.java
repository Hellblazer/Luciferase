package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * Luciferase-onv6v: {@code putRecord} refuses an id the bubble already holds. {@link BubbleLifecycle#transferEntities}
 * and {@link BubbleLifecycle#performJoin} meet that refusal when two bubbles hold one id (planted here directly
 * through the stores). The refusal still reaches the caller, as an exception, but no bubble is left half way:
 * every bubble holds exactly the records it held, whole.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleLifecycleDuplicateIdTest {

    private final List<EnhancedBubble> bubbles = new ArrayList<>();
    private BubbleLifecycle lifecycle;
    /** The bubble the join merged into, as a spy so that a test can see whether it was closed. */
    private EnhancedBubble merged;

    @BeforeEach
    void setUp() {
        lifecycle = new BubbleLifecycle(event -> { }) {
            @Override
            EnhancedBubble newMergedBubble(UUID id, byte level, long targetFrameMs) {
                merged = spy(super.newMergedBubble(id, level, targetFrameMs));
                return merged;
            }
        };
    }

    @AfterEach
    void tearDown() {
        bubbles.forEach(EnhancedBubble::close);
    }

    private EnhancedBubble bubble() {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        bubbles.add(bubble);
        return bubble;
    }

    private static EnhancedBubble.EntityRecord record(String id, float x, float vx, EntityType type, float radius) {
        return new EnhancedBubble.EntityRecord(id, new Point3f(x, x + 1f, x + 2f), type, 4L, new Vector3f(vx, -vx, 2f),
                                               type, radius);
    }

    private static Map<String, EnhancedBubble.EntityRecord> held(EnhancedBubble bubble) {
        var map = new HashMap<String, EnhancedBubble.EntityRecord>();
        bubble.getAllEntityRecords().forEach(r -> map.put(r.id(), r));
        return map;
    }

    @Test
    void transferEntities_whenTheTargetHoldsAnId_putsNothingAndTakesNothing() {
        var source = bubble();
        var target = bubble();
        for (int i = 0; i < 5; i++) {
            source.putRecord(record("e" + i, 10f + i, 1f + i, EntityType.PREY, 42f));
        }
        // the target's own record of e3 differs from the source's: it is not a copy
        target.putRecord(record("e3", 90f, 7f, EntityType.PREDATOR, 45f));
        var sourceBefore = held(source);
        var targetBefore = held(target);

        assertThrows(IllegalStateException.class, () -> lifecycle.transferEntities(source, target));

        assertEquals(sourceBefore, held(source), "the source still holds every record, whole");
        assertEquals(targetBefore, held(target), "the target holds only its own record, unchanged");
    }

    @Test
    void performJoin_whenBothBubblesHoldAnId_leavesBothBubblesAsTheyWere() {
        var b1 = bubble();
        var b2 = bubble();
        b1.putRecord(record("a", 10f, 1f, EntityType.PREY, 42f));
        b1.putRecord(record("b", 20f, 2f, EntityType.PREY, 42f));
        b2.putRecord(record("c", 30f, 3f, EntityType.PREDATOR, 45f));
        b2.putRecord(record("a", 11f, 4f, EntityType.PREDATOR, 45f));   // the same id as b1's "a"
        var before1 = held(b1);
        var before2 = held(b2);

        assertThrows(IllegalStateException.class, () -> lifecycle.performJoin(b1, b2, 0L));

        assertEquals(before1, held(b1), "b1 holds the records it held, whole");
        assertEquals(before2, held(b2), "b2 holds the records it held, whole");
        assertEquals(0, merged.entityCount(), "the merged bubble is empty");
        verify(merged).close();
    }

    /**
     * The undo of the first transfer fails as well (b1 refuses to take its own records back). The caller still
     * gets the original refusal, with the undo failure added as suppressed, and the merged bubble is closed.
     */
    @Test
    void performJoin_whenTheUndoFailsToo_throwsTheRefusalWithTheUndoFailureSuppressedAndClosesMerged() {
        var b1 = spy(bubble());
        var b2 = bubble();
        b1.putRecord(record("a", 10f, 1f, EntityType.PREY, 42f));
        b2.putRecord(record("a", 11f, 4f, EntityType.PREDATOR, 45f));   // the same id as b1's "a"
        doThrow(new IllegalStateException("undo refused")).when(b1).putRecord(any());

        var thrown = assertThrows(IllegalStateException.class, () -> lifecycle.performJoin(b1, b2, 0L));

        assertTrue(thrown.getMessage().contains("already in this store"), "the original refusal: " + thrown.getMessage());
        assertEquals(1, thrown.getSuppressed().length, "the undo failure rides along");
        assertEquals("undo refused", thrown.getSuppressed()[0].getMessage());
        verify(merged).close();
    }
}
