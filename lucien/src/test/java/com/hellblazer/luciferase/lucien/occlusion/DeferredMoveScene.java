// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;

import javax.vecmath.Point3f;
import java.util.Set;
import java.util.concurrent.locks.ReadWriteLock;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.tbvIds;

/**
 * An index with an entity hidden behind an occluder whose move is deferred, and whose dynamics took that move, for
 * tests outside this package. The move is to another hidden spot, so the deferral holds; or, for a deferral that is
 * over and not yet applied, to a visible spot, followed by a cull from a thread that holds the index's read lock.
 *
 * @author hal.hildebrand
 */
public final class DeferredMoveScene {

    /** The number of index kinds there is a scene for. */
    public static final int KINDS = DsocOcclusionScene.KINDS.length;

    private final DsocDeferredMoveTest.Setup setup;
    private final Point3f                    stored;

    private final boolean over;

    public DeferredMoveScene(int kind, boolean over) throws Exception {
        this.over = over;
        setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.KINDS[kind], false, true);
        setup.hideWithTbv();
        setup.index.getEntityManager().setClock(new TestClock(1_000));
        stored = setup.defer(over ? setup.visibleSpot : setup.hiddenSpot2);
        if (over) {
            var read = lockOf(setup.index).readLock();
            read.lock();
            try {
                cullNextFrame();
            } finally {
                read.unlock();
            }
        }
    }

    public AbstractSpatialIndex<?, LongEntityID, String> index() {
        return setup.index;
    }

    public LongEntityID entity() {
        return setup.e;
    }

    public byte level() {
        return setup.scene.kind.level();
    }

    /** Where the index holds the entity while the move is deferred. */
    public Point3f stored() {
        return new Point3f(stored);
    }

    /** Where the deferred move takes it. */
    public Point3f target() {
        return setup.at(over ? setup.visibleSpot : setup.hiddenSpot2);
    }

    /** A position that is neither. */
    public Point3f elsewhere() {
        return setup.at(over ? setup.hiddenSpot2 : setup.visibleSpot);
    }

    public int pendingMoves() {
        return setup.controller.deferredMoveCount();
    }

    /** Everything DSOC holds for the entity, as text to compare. */
    public String dsocState() throws Exception {
        var visibility = (VisibilityStateManager<LongEntityID>) field("visibilityManager");
        return "pending=" + pendingMoves() + " over=" + ((Set<?>) field("endedDeferrals")).contains(setup.e)
        + " visibility=" + visibility.getState(setup.e) + " tbv=" + tbvIds(setup.controller).contains(setup.e)
        + " needsUpdate=" + needingUpdate().contains(setup.e);
    }

    /** The flags, read without taking them: {@code getEntitiesNeedingUpdate} empties the set. */
    private Set<?> needingUpdate() throws Exception {
        var culler = field("occlusionCuller");
        var field = HierarchicalOcclusionCuller.class.getDeclaredField("entitiesNeedingUpdate");
        field.setAccessible(true);
        return (Set<?>) field.get(culler);
    }

    private Object field(String name) throws Exception {
        var field = DsocController.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(setup.controller);
    }

    private static ReadWriteLock lockOf(AbstractSpatialIndex<?, ?, ?> index) throws Exception {
        var field = AbstractSpatialIndex.class.getDeclaredField("lock");
        field.setAccessible(true);
        return (ReadWriteLock) field.get(index);
    }

    /** A frame and a cull: a move whose deferral no longer holds is applied by it. */
    public void cullNextFrame() {
        setup.index.nextFrame();
        setup.controller.frustumCullVisibleWithDSOC(setup.scene.frustum, setup.scene.eye);
    }

    public void applyDeferred() {
        setup.controller.applyAllDeferred();
    }
}
