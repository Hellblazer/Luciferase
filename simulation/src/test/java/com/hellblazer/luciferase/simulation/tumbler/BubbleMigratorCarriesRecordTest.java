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
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2): {@link BubbleMigrator} stages a bubble's entities on the target as
 * whole records, so velocity, type and sensing radius arrive with the entity.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleMigratorCarriesRecordTest {

    @Test
    void stagedEntitiesKeepVelocityTypeAndSensingRadius() throws Exception {
        var tumbler = new SpatialTumbler((byte) 5, 16.0);
        var migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(1), Duration.ofMillis(100), 5);
        migrator.setClock(new TestClock(1_000L));
        var sourceServerId = UUID.randomUUID();
        var targetServerId = UUID.randomUUID();
        tumbler.registerServer(sourceServerId);
        tumbler.registerServer(targetServerId);

        var sourceBubble = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
        sourceBubble.putRecord(new EnhancedBubble.EntityRecord("e1", new Point3f(1f, 0f, 0f), EntityType.PREY, 2L,
                                                               new Vector3f(1, -2, 3), EntityType.PREY, 42f));
        var targetBubble = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
        migrator.setBubbleTransferFactory((tgtServerId, src) -> targetBubble);

        var result = migrator.migrate(sourceBubble, sourceServerId, targetServerId).get(60, TimeUnit.SECONDS);

        assertThat(result.success()).as("migration result: %s", result.message()).isTrue();
        var staged = targetBubble.getAllEntityRecords().stream().filter(r -> r.id().equals("e1")).findFirst().orElseThrow();
        assertThat(staged.velocity()).isEqualTo(new Vector3f(1, -2, 3));
        assertThat(staged.type()).isEqualTo(EntityType.PREY);
        assertThat(staged.sensingRadius()).isEqualTo(42f);
    }
}
