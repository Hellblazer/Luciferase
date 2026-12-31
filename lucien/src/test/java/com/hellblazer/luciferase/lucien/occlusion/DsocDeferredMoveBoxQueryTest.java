// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code visitEntitiesIn} and {@code nearestEntity} with a move that DSOC has deferred: they see the stored box until
 * the move is applied, and then the new one.
 */
@Timeout(60)
class DsocDeferredMoveBoxQueryTest {

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void theBoxQueriesSeeADeferredMoveWhenItIsApplied(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(kind, false);
        t.hideWithTbv();
        var from = t.index.getEntityPosition(t.e);
        var to = t.at(t.farSpot);
        assertSeen(t, from, to);

        t.defer(t.farSpot);
        assertSeen(t, from, to);

        t.index.applyDeferredMoves();
        assertEquals(0, t.controller.deferredMoveCount());
        assertSeen(t, to, from);
    }

    /** The entity's box is at {@code at} and not at {@code notAt}, as both queries see it. */
    private static void assertSeen(DsocDeferredMoveTest.Setup t, Point3f at, Point3f notAt) {
        assertEquals(true, visits(t, at), "visited at " + at);
        assertEquals(true, isNearest(t, at), "nearest at " + at);
        assertEquals(false, visits(t, notAt), "not visited at " + notAt);
        assertEquals(false, isNearest(t, notAt), "not found at " + notAt);
    }

    private static boolean visits(DsocDeferredMoveTest.Setup t, Point3f at) {
        var visited = new ArrayList<LongEntityID>();
        t.index.visitEntitiesIn(new VolumeBounds(at.x, at.y, at.z, at.x, at.y, at.z), (id, content) -> {
            visited.add(id);
            return true;
        });
        return visited.contains(t.e);
    }

    /** Asks of the entity alone, and calls it touching, so that it is found only where its box lets it be asked. */
    private static boolean isNearest(DsocDeferredMoveTest.Setup t, Point3f at) {
        return t.index.nearestEntity(at, 0, (id, content) -> id.equals(t.e) ? 0 : Double.NaN).isPresent();
    }
}
