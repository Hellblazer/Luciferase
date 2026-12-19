package com.hellblazer.luciferase.simulation.tumbler;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Luciferase-onv6v: when the target bubble already holds an id of the source, {@code putRecord} refuses it and the
 * migration fails. Its rollback takes out only the records this migration staged. The id the target held is the
 * target's own, and it stays, whole.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleMigratorDuplicateIdTest {

    private static Map<String, EnhancedBubble.EntityRecord> held(EnhancedBubble bubble) {
        var map = new HashMap<String, EnhancedBubble.EntityRecord>();
        bubble.getAllEntityRecords().forEach(r -> map.put(r.id(), r));
        return map;
    }

    @Test
    void stagingRefused_rollbackKeepsTheTargetsOwnRecordOfTheId() throws Exception {
        var tumbler = new SpatialTumbler((byte) 5, 16.0);
        var migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(1), Duration.ofMillis(100), 5);
        migrator.setClock(new TestClock(1_000L));
        var sourceServerId = UUID.randomUUID();
        var targetServerId = UUID.randomUUID();
        tumbler.registerServer(sourceServerId);
        tumbler.registerServer(targetServerId);

        var sourceBubble = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
        for (int i = 0; i < 6; i++) {
            sourceBubble.putRecord(new EnhancedBubble.EntityRecord("s" + i, new Point3f(1f + i, 0f, 0f), EntityType.PREY,
                                                                   2L, new Vector3f(1 + i, -2, 3), EntityType.PREY, 42f));
        }
        var targetBubble = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
        // the target's own record of s3 is not the source's
        targetBubble.putRecord(new EnhancedBubble.EntityRecord("s3", new Point3f(9f, 9f, 9f), EntityType.PREDATOR, 5L,
                                                               new Vector3f(7, 7, 7), EntityType.PREDATOR, 45f));
        migrator.setBubbleTransferFactory((tgtServerId, src) -> targetBubble);
        var sourceBefore = held(sourceBubble);
        var targetBefore = held(targetBubble);

        var result = migrator.migrate(sourceBubble, sourceServerId, targetServerId).get(60, TimeUnit.SECONDS);

        assertThat(result.success()).as("a refused staging fails the migration: %s", result.message()).isFalse();
        assertThat(held(sourceBubble)).as("the source stays authoritative and whole").isEqualTo(sourceBefore);
        assertThat(held(targetBubble)).as("the target holds only its own record, unchanged").isEqualTo(targetBefore);
    }
}
