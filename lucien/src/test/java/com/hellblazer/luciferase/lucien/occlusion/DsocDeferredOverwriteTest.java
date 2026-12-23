// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.Entity;
import com.hellblazer.luciferase.lucien.entity.EntityManager;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A direct write holds no index lock, so it can come between the check that a deferred move is still the entity's and
 * the apply of that move. The write is newer than the move and must not be overwritten by it (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DsocDeferredOverwriteTest {

    enum Write { MOVE, REWRITE_MOVED, REWRITE_IN_PLACE }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aDirectWriteDuringTheApplyOfADeferredMoveWins(Write write) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.KINDS[0], false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot);
        var index = t.index;
        var manager = index.getEntityManager();
        var written = write == Write.REWRITE_IN_PLACE ? stored : awayFromTheTarget(t);
        var writer = new Thread(() -> {
            if (write == Write.MOVE) {
                manager.updateEntityPosition(t.e, written);
            } else {
                manager.createOrUpdateEntity(t.e, "rewritten", written, null);
            }
        });

        // The controller calls the applier after it has checked the move: start the write there, and let the apply go
        // on only when the writer has either finished or is waiting for the apply.
        var applier = applierOf(t.controller);
        t.controller.setMoveApplier((id, position, level) -> {
            startAndAwaitTheApply(writer);
            applier.apply(id, position, level);
        });
        t.controller.applyAllDeferred();

        assertTheWriteWon(t, writer, written);
    }

    /** The apply leaves the entity in no node for a moment: a rewrite starting there has moved it all the same. */
    @Test
    void aRewriteStartedWhileTheApplyHasTheEntityUnfiledIsFound() throws Exception {
        var t = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.KINDS[0], false);
        t.hideWithTbv();
        t.defer(t.farSpot);
        var manager = t.index.getEntityManager();
        var written = awayFromTheTarget(t);
        var writer = new Thread(() -> manager.createOrUpdateEntity(t.e, "rewritten", written, null));
        var applyThread = Thread.currentThread();
        manager.addChangeListener(changed -> {
            if (Thread.currentThread() == applyThread && writer.getState() == Thread.State.NEW && t.e.equals(changed)
            && manager.getEntityLocations(changed).isEmpty()) {
                startAndAwaitTheApply(writer);
            }
        });

        t.controller.applyAllDeferred();

        assertTheWriteWon(t, writer, written);
    }

    /** A position near no cell the deferred move to the far spot files the entity in: the opposite corner. */
    private static Point3f awayFromTheTarget(DsocDeferredMoveTest.Setup t) {
        var far = t.farSpot;
        return t.at(new float[] { far[0] < 0.5f ? 0.93f : 0.07f, far[1] < 0.5f ? 0.93f : 0.07f,
                                  far[2] < 0.5f ? 0.93f : 0.07f });
    }

    private static void assertTheWriteWon(DsocDeferredMoveTest.Setup t, Thread writer, Point3f written)
    throws InterruptedException {
        writer.join(TimeUnit.SECONDS.toMillis(30));
        var index = t.index;
        assertEquals(Thread.State.TERMINATED, writer.getState(), "the write was made during the apply");
        assertEquals(written, index.getEntityPosition(t.e), "the newer write stands");
        assertEquals(0, t.controller.deferredMoveCount());
        // The apply filed the entity at the older move's target
        assertTrue(index.getEntityManager().entitiesAwayFromNodes().contains(t.e), "recorded as away from its nodes");
        // A search that stops at the nearest entity and looks no further than a few units goes by the cells around
        // the position, and by the record
        assertEquals(List.of(t.e), index.kNearestNeighbors(written, 1, 4f), "and a query at that position finds it");
    }

    /** Starts the writer and waits until it has finished or is blocked on the entity, which the apply holds. */
    private static void startAndAwaitTheApply(Thread writer) {
        writer.start();
        while (writer.isAlive() && !waitingForTheApply(writer)) {
            Thread.yield();
        }
    }

    private static boolean waitingForTheApply(Thread writer) {
        return writer.getState() == Thread.State.BLOCKED && Arrays.stream(writer.getStackTrace()).anyMatch(
        frame -> frame.getClassName().equals(Entity.class.getName())
        || frame.getClassName().equals(EntityManager.class.getName()));
    }

    @SuppressWarnings("unchecked")
    private static DsocController.MoveApplier<LongEntityID> applierOf(DsocController<?, LongEntityID, String> controller)
    throws Exception {
        var field = DsocController.class.getDeclaredField("moveApplier");
        field.setAccessible(true);
        var applier = (DsocController.MoveApplier<LongEntityID>) field.get(controller);
        assertNotNull(applier);
        return applier;
    }
}
