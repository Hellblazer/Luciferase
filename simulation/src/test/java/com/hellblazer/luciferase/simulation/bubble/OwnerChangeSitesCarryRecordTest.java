package com.hellblazer.luciferase.simulation.bubble;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2): the owner-change sites outside the split, collapse, merge and demo
 * move that this step also converts ({@link TetrahedralMigration}, {@link BubbleLifecycle#transferEntities})
 * carry the whole record.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class OwnerChangeSitesCarryRecordTest {

    private static EnhancedBubble.EntityRecord record() {
        return new EnhancedBubble.EntityRecord("e1", new Point3f(10, 20, 30), EntityType.PREY, 4L,
                                               new Vector3f(1, -2, 3), EntityType.PREY, 42f);
    }

    private static void assertCarried(EnhancedBubble bubble) {
        var r = bubble.getAllEntityRecords().stream().filter(x -> x.id().equals("e1")).findFirst().orElseThrow();
        assertEquals(new Vector3f(1, -2, 3), r.velocity());
        assertEquals(EntityType.PREY, r.type());
        assertEquals(42f, r.sensingRadius());
        assertEquals(new Point3f(10, 20, 30), r.position());
    }

    @Test
    void tetrahedralMigration_movesTheRecordWhole() {
        var grid = new TetreeBubbleGrid((byte) 1);
        grid.createBubbles(2, (byte) 1, 16);
        var it = grid.getAllBubbles().iterator();
        var src = it.next();
        var dst = it.next();
        var srcKey = src.bounds().rootKey();
        var dstKey = dst.bounds().rootKey();
        src.putRecord(record());

        var checker = mock(TetrahedralContainmentChecker.class);
        when(checker.checkMigrations(src)).thenReturn(List.of(new TetrahedralContainmentChecker.MigrationRecord(
            "e1", srcKey, dstKey, new Point3f(5_000_000f, 5_000_000f, 5_000_000f), null)));
        var router = mock(TetrahedralMigrationRouter.class);
        when(router.routeMigration(any())).thenReturn(
            new TetrahedralMigrationRouter.MigrationDecision("e1", srcKey, dstKey, 1.0f, false));

        var migration = new TetrahedralMigration(grid, checker, router);
        migration.checkMigrations(0L);

        assertEquals(1, migration.getMetrics().getTotalMigrations(), "the migration must have run");
        assertEquals(0, src.entityCount());
        assertEquals(1, dst.entityCount());
        assertCarried(dst);
    }

    @Test
    void bubbleLifecycleTransferEntities_movesTheRecordsWhole() {
        var source = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        var target = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        try {
            source.putRecord(record());

            new BubbleLifecycle(event -> { }).transferEntities(source, target);

            assertEquals(0, source.entityCount());
            assertCarried(target);
        } finally {
            source.close();
            target.close();
        }
    }
}
