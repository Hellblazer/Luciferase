package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2): a bubble's entity record carries velocity, type and sensing radius,
 * and {@link EnhancedBubble#takeRecord} / {@link EnhancedBubble#putRecord} move it whole.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class EntityRecordMoveTest {

    private static final byte LEVEL = 10;

    private EnhancedBubble a;
    private EnhancedBubble b;

    @BeforeEach
    void setUp() {
        a = new EnhancedBubble(UUID.randomUUID(), LEVEL, 10L);
        b = new EnhancedBubble(UUID.randomUUID(), LEVEL, 10L);
    }

    @AfterEach
    void tearDown() {
        a.close();
        b.close();
    }

    private static EnhancedBubble.EntityRecord record(String id, Point3f p, Vector3f v, EntityType type, float radius) {
        return new EnhancedBubble.EntityRecord(id, p, type, 7L, v, type, radius);
    }

    private static EnhancedBubble.EntityRecord find(EnhancedBubble bubble, String id) {
        return bubble.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    private static void assertSameRecord(EnhancedBubble.EntityRecord expected, EnhancedBubble.EntityRecord actual) {
        assertNotNull(actual);
        assertEquals(expected.id(), actual.id());
        assertEquals(expected.position(), actual.position());
        assertEquals(expected.content(), actual.content());
        assertEquals(expected.addedBucket(), actual.addedBucket());
        assertEquals(expected.velocity(), actual.velocity());
        assertEquals(expected.type(), actual.type());
        assertEquals(expected.sensingRadius(), actual.sensingRadius());
    }

    // ---- what addEntity(id, position, content) sets (residual 086w7 item 5) ----

    @Test
    void addEntity_setsZeroVelocityTypeFromAnEntityTypeContentAndZeroRadius() {
        a.addEntity("prey", new Point3f(10, 20, 30), EntityType.PREY);

        var r = find(a, "prey");
        assertEquals(new Vector3f(0, 0, 0), r.velocity());
        assertEquals(EntityType.PREY, r.type());
        assertEquals(0f, r.sensingRadius());
        assertEquals(EntityType.PREY, r.content());
    }

    @Test
    void addEntity_givesNullTypeWhenTheContentIsNotAnEntityType() {
        a.addEntity("plain", new Point3f(10, 20, 30), "some content");
        a.addEntity("none", new Point3f(11, 20, 30), null);

        assertNull(find(a, "plain").type());
        assertNull(find(a, "none").type());
        assertEquals(new Vector3f(), find(a, "none").velocity());
        assertEquals(0f, find(a, "none").sensingRadius());
    }

    @Test
    void theFourArgumentRecordConstructorUsesTheSameDefaults() {
        var r = new EnhancedBubble.EntityRecord("x", new Point3f(1, 2, 3), EntityType.PREDATOR, 5L);

        assertEquals(new Vector3f(), r.velocity());
        assertEquals(EntityType.PREDATOR, r.type());
        assertEquals(0f, r.sensingRadius());
        assertEquals(5L, r.addedBucket());
    }

    // ---- put and take ----

    @Test
    void putRecord_storesTheWholeRecord_andEveryReadReturnsIt() {
        var in = record("e1", new Point3f(10, 20, 30), new Vector3f(1, -2, 3), EntityType.PREY, 42f);
        a.putRecord(in);

        assertEquals(1, a.entityCount());
        assertSameRecord(in, find(a, "e1"));
        assertSameRecord(in, a.queryRange(new Point3f(10, 20, 30), 5f).get(0));
        assertSameRecord(in, a.kNearestNeighbors(new Point3f(10, 20, 30), 1).get(0));
    }

    @Test
    void takeRecord_removesTheEntityAndReturnsTheWholeRecord() {
        var in = record("e1", new Point3f(10, 20, 30), new Vector3f(1, -2, 3), EntityType.PREDATOR, 45f);
        a.putRecord(in);

        var out = a.takeRecord("e1");

        assertSameRecord(in, out);
        assertEquals(0, a.entityCount());
        assertFalse(a.getEntities().contains("e1"));
        assertTrue(a.queryRange(new Point3f(10, 20, 30), 5f).isEmpty());
        assertNull(a.bounds(), "the bounds follow the removal");
    }

    @Test
    void takeRecord_ofAnEntityTheBubbleDoesNotHold_returnsNullAndChangesNothing() {
        a.addEntity("held", new Point3f(10, 20, 30), null);

        assertNull(a.takeRecord("absent"));
        assertEquals(1, a.entityCount());
    }

    @Test
    void takeThenPut_betweenBubbles_movesTheRecordWhole() {
        var in = record("e1", new Point3f(10, 20, 30), new Vector3f(1, -2, 3), EntityType.PREY, 42f);
        a.putRecord(in);

        b.putRecord(a.takeRecord("e1"));

        assertEquals(0, a.entityCount());
        assertSameRecord(in, find(b, "e1"));
    }

    // ---- aliasing ----

    @Test
    void putRecord_copiesTheCallersVelocity() {
        var v = new Vector3f(1, 2, 3);
        a.putRecord(record("e1", new Point3f(10, 20, 30), v, EntityType.PREY, 42f));

        v.set(9, 9, 9);

        assertEquals(new Vector3f(1, 2, 3), find(a, "e1").velocity());
    }

    @Test
    void aReturnedRecordsVelocityIsACopy() {
        a.putRecord(record("e1", new Point3f(10, 20, 30), new Vector3f(1, 2, 3), EntityType.PREY, 42f));

        a.queryRange(new Point3f(10, 20, 30), 5f).get(0).velocity().set(9, 9, 9);
        a.takeRecord("e1");  // a take returns the stored value, which must also be unaffected
        a.putRecord(record("e1", new Point3f(10, 20, 30), new Vector3f(1, 2, 3), EntityType.PREY, 42f));
        a.getAllEntityRecords().get(0).velocity().set(8, 8, 8);

        assertEquals(new Vector3f(1, 2, 3), find(a, "e1").velocity());
    }

    // ---- updates in place ----

    @Test
    void updateEntityPosition_withAVelocity_replacesTheVelocityAndKeepsTypeAndRadius() {
        a.putRecord(record("e1", new Point3f(10, 20, 30), new Vector3f(1, 2, 3), EntityType.PREY, 42f));

        a.updateEntityPosition("e1", new Point3f(11, 21, 31), new Vector3f(4, 5, 6));

        var r = find(a, "e1");
        assertEquals(new Point3f(11, 21, 31), r.position());
        assertEquals(new Vector3f(4, 5, 6), r.velocity());
        assertEquals(EntityType.PREY, r.type());
        assertEquals(42f, r.sensingRadius());
        assertEquals(7L, r.addedBucket());
    }

    @Test
    void updateEntityPosition_withoutAVelocity_keepsTheVelocity() {
        a.putRecord(record("e1", new Point3f(10, 20, 30), new Vector3f(1, 2, 3), EntityType.PREY, 42f));

        a.updateEntityPosition("e1", new Point3f(11, 21, 31));

        assertEquals(new Vector3f(1, 2, 3), find(a, "e1").velocity());
        assertEquals(new Point3f(11, 21, 31), find(a, "e1").position());
    }

    // ---- refusals ----

    /**
     * addEntity of an id the bubble already holds changed nothing visible and left the index in an unspecified
     * state. A record arriving for an id the bubble owns is a bug in the caller, because ownership is exclusive,
     * so putRecord refuses it, before it changes anything.
     */
    @Test
    void putRecord_ofAnIdTheBubbleAlreadyHolds_isRefusedAndChangesNothing() {
        var held = record("e1", new Point3f(10, 20, 30), new Vector3f(1, 2, 3), EntityType.PREY, 42f);
        a.putRecord(held);

        var ex = assertThrows(IllegalStateException.class,
                              () -> a.putRecord(record("e1", new Point3f(50, 60, 70), new Vector3f(9, 9, 9),
                                                       EntityType.PREDATOR, 45f)));

        assertTrue(ex.getMessage().contains("e1"), "the message names the id: " + ex.getMessage());
        assertEquals(1, a.entityCount());
        assertSameRecord(held, find(a, "e1"));
    }

    @Test
    void aNegativeOrNaNSensingRadius_isRefused() {
        var p = new Point3f(10, 20, 30);
        var v = new Vector3f();

        assertThrows(IllegalArgumentException.class, () -> new EnhancedBubble.EntityRecord("e", p, null, 0L, v, null, -1f));
        assertThrows(IllegalArgumentException.class,
                     () -> new EnhancedBubble.EntityRecord("e", p, null, 0L, v, null, Float.NaN));
        assertEquals(0f, new EnhancedBubble.EntityRecord("e", p, null, 0L, v, null, 0f).sensingRadius());
    }

    @Test
    void theStoresRecordRefusesANegativeOrNaNSensingRadiusToo() {
        var p = new Point3f(10, 20, 30);
        var v = new Vector3f();

        assertThrows(IllegalArgumentException.class,
                     () -> new BubbleEntityStore.BubbleEntityRecord("e", p, null, 0L, v, null, -0.5f));
        assertThrows(IllegalArgumentException.class,
                     () -> new BubbleEntityStore.BubbleEntityRecord("e", p, null, 0L, v, null, Float.NaN));
    }
}
