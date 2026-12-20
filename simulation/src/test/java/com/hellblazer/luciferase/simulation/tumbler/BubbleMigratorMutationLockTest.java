package com.hellblazer.luciferase.simulation.tumbler;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Luciferase-pwhyp: {@link BubbleMigrator} holds the mutation locks of its source and target from the snapshot to the
 * commit, in the order every writer takes them ({@link MutationLocks}), so a split or move of the same bubble cannot
 * interleave with a migration.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleMigratorMutationLockTest {

    @Test
    void aWriterOfTheSourceWaitsForTheMigrationToFinish() throws Exception {
        var tumbler = new SpatialTumbler((byte) 5, 16.0);
        var migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(30), Duration.ofSeconds(20), 5);
        migrator.setClock(new TestClock(1_000L));
        var sourceServerId = UUID.randomUUID();
        var targetServerId = UUID.randomUUID();
        tumbler.registerServer(sourceServerId);
        tumbler.registerServer(targetServerId);

        var source = new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class));
        source.addEntity("r1", new Point3f(1f, 0f, 0f), "c1");
        source.addEntity("r2", new Point3f(2f, 0f, 0f), "c2");
        var target = spy(new Bubble(UUID.randomUUID(), (byte) 5, 16L, mock(Transport.class)));

        // The migration is held in its neighbour-ACK wait, after staging and before the commit
        var inAckWait = new CountDownLatch(1);
        var ack = new CompletableFuture<Void>();
        doAnswer(invocation -> {
            inAckWait.countDown();
            return ack;
        }).when(target).broadcastMoveAsync();
        migrator.setBubbleTransferFactory((server, src) -> target);

        var migration = migrator.migrate(source, sourceServerId, targetServerId);
        assertThat(inAckWait.await(10, TimeUnit.SECONDS)).as("the migration reached its ACK wait").isTrue();
        assertThat(target.entityCount()).as("both entities are staged").isEqualTo(2);

        // A writer of the source, as a split or a move is: it takes the source's mutation lock and changes it
        var writerDone = new AtomicBoolean();
        var writer = new Thread(() -> {
            try (var ignored = MutationLocks.lock(source)) {
                source.removeEntity("r1");
                writerDone.set(true);
            }
        }, "writer");
        writer.start();
        var deadline = System.nanoTime() + 10_000_000_000L;
        while (writer.getState() != Thread.State.WAITING && writer.isAlive() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(writer.getState()).as("the writer waits for the migration's locks").isEqualTo(Thread.State.WAITING);
        assertThat(writerDone.get()).isFalse();
        assertThat(source.hasEntity("r1")).as("the source is unchanged while the migration holds it").isTrue();

        ack.complete(null);
        var result = migration.get(10, TimeUnit.SECONDS);
        writer.join(10_000);

        assertThat(result.success()).as("migration result: %s", result.message()).isTrue();
        assertThat(writer.isAlive()).isFalse();
        assertThat(writerDone.get()).as("the writer ran after the migration committed").isTrue();
        assertThat(target.hasEntity("r1")).as("the target holds what the snapshot held").isTrue();
        assertThat(target.entityCount()).isEqualTo(2);
    }
}
