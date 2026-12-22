/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What DSOC keeps per entity is dropped when the entity goes: removed, replaced, or the index cleared. The visibility
 * state of an entity is created when it is updated or culled, so an index that sees entities come and go (every
 * frame of a game) held one record for every id it has ever held, and the heap grew with the number of ids, not with
 * the number of entities (found by {@code DSOCMemoryStressTest}, whose heap bound failed by 2 MB on 100 000 ids).
 *
 * @author hal.hildebrand
 */
class DsocEntityStateLifecycleTest {

    @SuppressWarnings("rawtypes")
    private static Object visibilityManager(DsocController controller) throws Exception {
        Field f = DsocController.class.getDeclaredField("visibilityManager");
        f.setAccessible(true);
        return f.get(controller);
    }

    @SuppressWarnings("rawtypes")
    static int stateCount(DsocController controller) throws Exception {
        var vm = visibilityManager(controller);
        Field f = vm.getClass().getDeclaredField("entityStates");
        f.setAccessible(true);
        return ((Map) f.get(vm)).size();
    }

    @SuppressWarnings("rawtypes")
    static int tbvCount(DsocController controller) throws Exception {
        var vm = visibilityManager(controller);
        Field f = vm.getClass().getDeclaredField("activeTBVs");
        f.setAccessible(true);
        return ((Map) f.get(vm)).size();
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void markForUpdate(DsocController controller, LongEntityID id) throws Exception {
        Field f = DsocController.class.getDeclaredField("occlusionCuller");
        f.setAccessible(true);
        var culler = f.get(controller);
        var m = culler.getClass().getDeclaredMethod("markEntityForUpdate", com.hellblazer.luciferase.lucien.entity.EntityID.class);
        m.setAccessible(true);
        m.invoke(culler, id);
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> indexOf(DsocOcclusionScene.Kind kind) {
        var index = kind.factory().get();
        index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true), 256,
                         256);
        return index;
    }

    private static Point3f at(DsocOcclusionScene.Kind kind, int i) {
        float s = kind.scale();
        return new Point3f((0.3f + 0.0004f * (i % 300)) * s, (0.1f + 0.0002f * (i % 100)) * s, (0.2f + 0.001f * (i % 50)) * s);
    }

    /** Entities that are inserted, updated (which records them visible) and removed leave no state behind. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void removedEntitiesLeaveNoVisibilityState(DsocOcclusionScene.Kind kind) throws Exception {
        var index = indexOf(kind);
        var controller = controllerOf(index);
        for (int cycle = 0; cycle < 5; cycle++) {
            var ids = new ArrayList<LongEntityID>();
            for (int i = 0; i < 60; i++) {
                var id = new LongEntityID(cycle * 100L + i);
                ids.add(id);
                index.insert(id, at(kind, i), kind.level(), "e" + i);
            }
            for (int i = 0; i < ids.size(); i++) {
                index.updateEntity(ids.get(i), at(kind, i + 7), kind.level());
            }
            assertEquals(60, stateCount(controller), kind + ": every updated entity has a state while it is there");
            for (var id : ids) {
                index.removeEntity(id);
            }
            assertEquals(0, stateCount(controller), kind + ": cycle " + cycle + ": removed entities keep no state");
        }
    }

    /** An entity that is inserted again starts without the state of the one it replaces. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void anEntityInsertedOverAnotherStartsClean(DsocOcclusionScene.Kind kind) throws Exception {
        var index = indexOf(kind);
        var controller = controllerOf(index);
        var id = new LongEntityID(1);
        index.insert(id, at(kind, 1), kind.level(), "a");
        index.updateEntity(id, at(kind, 2), kind.level());
        assertEquals(1, stateCount(controller));
        index.insert(id, at(kind, 3), kind.level(), "b");
        assertEquals(0, stateCount(controller), kind + ": the replacement has no state yet");
    }

    /** Clearing the index drops every state. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void clearingTheIndexDropsEveryState(DsocOcclusionScene.Kind kind) throws Exception {
        var index = indexOf(kind);
        var controller = controllerOf(index);
        for (int i = 0; i < 40; i++) {
            var id = new LongEntityID(i);
            index.insert(id, at(kind, i), kind.level(), "e" + i);
            index.updateEntity(id, at(kind, i + 3), kind.level());
        }
        assertEquals(40, stateCount(controller));
        index.clear();
        assertEquals(0, stateCount(controller), kind + ": cleared");
    }

    /** An entity that was flagged for an update and then removed is not reported as needing one. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void aRemovedEntityIsNotReportedAsNeedingAnUpdate(DsocOcclusionScene.Kind kind) throws Exception {
        var index = indexOf(kind);
        var controller = controllerOf(index);
        var gone = new LongEntityID(1);
        var kept = new LongEntityID(2);
        index.insert(gone, at(kind, 1), kind.level(), "a");
        index.insert(kept, at(kind, 2), kind.level(), "b");
        markForUpdate(controller, gone);
        markForUpdate(controller, kept);
        index.removeEntity(gone);
        Set<LongEntityID> needing = index.getEntitiesNeedingUpdate();
        assertFalse(needing.contains(gone), kind + ": the removed entity is not asked to update");
        assertTrue(needing.contains(kept), kind + ": the other entity still is");
    }

    /**
     * States made by a cull, not by an update: a cull records every entity it tests as visible, hidden or out of view.
     * Removing the entities leaves none of them behind.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void statesMadeByACullAreDroppedWithTheEntities(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 300, 10, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ARC);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation();
        scene.applyCameraToIndex();
        var controller = controllerOf(scene.index);
        assertEquals(0, stateCount(controller), kind + ": no state before a cull");
        scene.index.frustumCullVisible(scene.frustum, scene.eye);
        int made = stateCount(controller);
        assertTrue(made > 100, kind + ": the cull made a state for the entities it tested: " + made);
        var all = new ArrayList<LongEntityID>(scene.smallIds);
        all.addAll(scene.occluderIds);
        for (var id : all) {
            scene.index.removeEntity(id);
        }
        assertEquals(0, stateCount(controller), kind + ": removed entities keep no state");
        assertEquals(0, tbvCount(controller), kind + ": and no TBV");
    }

    /** A hidden entity's TBV is dropped with it: on removal, on insertion over it, and when the index is cleared. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void aTbvIsDroppedWithItsEntity(DsocOcclusionScene.Kind kind) throws Exception {
        for (int how = 0; how < 3; how++) {
            var t = new DsocDeferredMoveTest.Setup(kind, false);
            t.hideWithTbv();
            assertEquals(1, tbvCount(t.controller), kind + ": the hidden entity holds a TBV");
            switch (how) {
                case 0 -> t.index.removeEntity(t.e);
                case 1 -> t.index.insert(t.e, t.at(t.visibleSpot), kind.level(), "again");
                default -> t.index.clear();
            }
            assertEquals(0, tbvCount(t.controller), kind + ": the TBV is gone (" + new String[] { "removed", "inserted over",
                                                                                                 "cleared" }[how] + ")");
        }
    }
}
