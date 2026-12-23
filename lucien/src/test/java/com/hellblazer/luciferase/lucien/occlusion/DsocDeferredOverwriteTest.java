// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.Entity;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Arrays;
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
        var written = write == Write.REWRITE_IN_PLACE ? stored : t.at(t.hiddenSpot2);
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
            writer.start();
            while (writer.isAlive() && !waitingForTheApply(writer)) {
                Thread.yield();
            }
            applier.apply(id, position, level);
        });
        t.controller.applyAllDeferred();
        writer.join(TimeUnit.SECONDS.toMillis(30));

        assertEquals(Thread.State.TERMINATED, writer.getState(), "the write was made during the apply");
        assertEquals(written, index.getEntityPosition(t.e), "the newer write stands");
        assertEquals(0, t.controller.deferredMoveCount());
        assertTrue(t.knnFinds(written), "and a query at that position finds the entity");
    }

    /** Blocked writing the position of the entity, which the apply holds. */
    private static boolean waitingForTheApply(Thread writer) {
        return writer.getState() == Thread.State.BLOCKED && Arrays.stream(writer.getStackTrace()).anyMatch(
        frame -> frame.getClassName().equals(Entity.class.getName()) && frame.getMethodName().equals("setPosition"));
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
