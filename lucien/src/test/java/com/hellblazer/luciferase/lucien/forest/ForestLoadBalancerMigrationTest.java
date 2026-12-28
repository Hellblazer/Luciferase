/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-fhc9: {@link ForestLoadBalancer} migration must (1) preserve each entity's refinement level
 * (not re-insert at a hardcoded level 0), (2) select an SFC-contiguous block (not a random sample), and
 * (3) run a ghost-rebuild hook once after a non-empty batch (ghosts are stale after entities move trees).
 *
 * @author hal.hildebrand
 */
class ForestLoadBalancerMigrationTest {

    private static final byte LEVEL = 10;

    private record Fixture(ForestLoadBalancer<MortonKey, LongEntityID, String> balancer,
                           Octree<LongEntityID, String> source,
                           Octree<LongEntityID, String> target,
                           Map<Integer, SpatialIndex<MortonKey, LongEntityID, String>> trees,
                           Map<LongEntityID, Point3f> positions) { }

    private static Fixture fixture(int entityCount) {
        var gen = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(gen);
        var target = new Octree<LongEntityID, String>(gen);
        var positions = new HashMap<LongEntityID, Point3f>();
        for (int i = 0; i < entityCount; i++) {
            var id = new LongEntityID(i);
            var pos = new Point3f(100 + i, 100, 100);
            positions.put(id, pos);
            source.insert(id, pos, LEVEL, "e" + i);
        }
        var trees = new HashMap<Integer, SpatialIndex<MortonKey, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        return new Fixture(new ForestLoadBalancer<>(), source, target, trees, positions);
    }

    /** Content is what an entity carries and may be null: the entity moves all the same. */
    @Test
    void anEntityWithoutContentIsMigrated() {
        var f = fixture(0);
        var id = new LongEntityID(0);
        var pos = new Point3f(100, 100, 100);
        f.positions().put(id, pos);
        f.source().insert(id, pos, LEVEL, null);
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(id), 0.5);

        f.balancer().executeMigration(plan, f.trees(), (e, pt) -> pt.set(f.positions().get(e)));

        assertTrue(f.target().containsEntity(id), "migrated to the target");
        assertFalse(f.source().containsEntity(id), "and gone from the source");
    }

    @Test
    void migrationPreservesEntityLevel() {
        var f = fixture(20);
        var ids = new java.util.HashSet<LongEntityID>();
        for (int i = 0; i < 10; i++) {
            ids.add(new LongEntityID(i));
        }
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, ids, 0.5);

        f.balancer().executeMigration(plan, f.trees(), (id, pt) -> pt.set(f.positions().get(id)));

        assertEquals(10, f.target().entityCount(), "ten entities migrated");
        for (var id : ids) {
            var locations = f.target().getEntityLocations(id);
            assertFalse(locations.isEmpty(), "migrated entity " + id + " must be located in the target");
            for (var key : locations) {
                assertEquals(LEVEL, key.getLevel(),
                             "migrated entity must keep its source level " + LEVEL + ", not be coarsened to 0");
            }
        }
    }

    @Test
    void anEntityTheSourceReachesFromItsRootIsReachedInTheTarget() {
        var gen = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(gen, 4, (byte) 21);
        var target = new Octree<LongEntityID, String>(gen);
        source.insert(new LongEntityID(0), new Point3f(100, 100, 100), (byte) 0, "e0");
        for (int i = 1; i <= 12; i++) {
            source.insert(new LongEntityID(i), new Point3f(100 + (1 << (8 + i)), 100, 100), (byte) 0, "e" + i);
        }
        var probe = new LongEntityID(0);
        var at = new Point3f(100, 100, 100);
        assertTrue(source.getEntityLocations(probe).iterator().next().getLevel() > 2, "fixture: the probe is deep");
        var trees = new HashMap<Integer, SpatialIndex<MortonKey, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(probe), 0.5);

        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(plan, trees,
                                                                                  (id, pt) -> pt.set(at));

        assertTrue(target.lookup(at, (byte) 0).contains(probe), "lookup from the root");
    }

    /** An Octree that refuses inserts. */
    private static final class RefusingOctree extends Octree<LongEntityID, String> {
        private RefusingOctree() {
            super(new SequentialLongIDGenerator());
        }

        @Override
        public void insert(LongEntityID entityId, Point3f position, byte level, String content) {
            throw new IllegalStateException("forced " + entityId);
        }
    }

    private static void migrateFirst(Fixture f, SpatialIndex<MortonKey, LongEntityID, String> target) {
        f.trees().put(1, target);
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(new LongEntityID(0)), 0.5);
        f.balancer().executeMigration(plan, f.trees(), (id, pt) -> pt.set(f.positions().get(id)));
    }

    @Test
    void anEntityTheTargetRefusesStaysInItsSource() {
        var f = fixture(2);
        var target = new RefusingOctree();

        migrateFirst(f, target);

        assertEquals("e0", f.source().getEntity(new LongEntityID(0)));
        assertEquals(2, f.source().entityCount());
        assertEquals(0, target.entityCount());
    }

    /** An index finishes an insert whose change listener fails, and then throws: that move is completed. */
    @Test
    void anEntityWhoseTargetListenerFailsIsInTheTargetAlone() {
        var f = fixture(2);
        f.target().getEntityManager().addChangeListener(changed -> {
            throw new IllegalStateException("listener");
        });
        var rebuilt = new AtomicInteger();
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(new LongEntityID(0)), 0.5);

        f.balancer().executeMigration(plan, f.trees(), (id, pt) -> pt.set(f.positions().get(id)),
                                      rebuilt::incrementAndGet);

        assertEquals("e0", f.target().getEntity(new LongEntityID(0)));
        assertFalse(f.source().containsEntity(new LongEntityID(0)));
        assertEquals(1, f.source().entityCount());
        assertEquals(1, rebuilt.get());
    }

    /**
     * Memory-efficient spanning files a large entity at its centre and then spans it: a failure of the second step
     * leaves it in one node, and the move has not been made.
     */
    @Test
    void anEntityTheTargetFiledOnlyPartOfStaysInItsSource() {
        var f = fixture(2);
        var id = new LongEntityID(0);
        f.source().getEntityManager().setEntityBounds(id, new EntityBounds(f.positions().get(id), 4000));
        var reached = new AtomicInteger();
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 21,
                                                      EntitySpanningPolicy.memoryOptimized()) {
            @Override
            protected void insertWithSpanning(LongEntityID entityId, EntityBounds bounds, byte level) {
                reached.set(getEntityLocations(entityId).size());
                throw new IllegalStateException("forced " + entityId);
            }
        };

        migrateFirst(f, target);

        assertEquals(1, reached.get(), "precondition: filed at the centre before the spanning write");
        assertEquals("e0", f.source().getEntity(id));
        assertFalse(target.containsEntity(id), "nothing left of it");
    }

    @Test
    void anEntityWhoseIdTheTargetHoldsStaysInItsSource() {
        var f = fixture(2);
        f.target().insert(new LongEntityID(0), new Point3f(500, 500, 500), LEVEL, "another");

        migrateFirst(f, f.target());

        assertEquals("e0", f.source().getEntity(new LongEntityID(0)));
        assertEquals("another", f.target().getEntity(new LongEntityID(0)));
    }

    /** An Octree whose spanning insert fails, after the entity's record has been written. */
    private static final class UnfilingOctree extends Octree<LongEntityID, String> {
        private UnfilingOctree() {
            super(new SequentialLongIDGenerator(), 10, (byte) 21, EntitySpanningPolicy.withSpanning());
        }

        @Override
        protected void insertWithSpanning(LongEntityID entityId, EntityBounds bounds, byte level) {
            throw new IllegalStateException("forced " + entityId);
        }
    }

    @Test
    void anEntityTheTargetFilesInNoNodeStaysInItsSource() {
        var f = fixture(2);
        var id = new LongEntityID(0);
        f.source().getEntityManager().setEntityBounds(id, new EntityBounds(f.positions().get(id), 500));
        var target = new UnfilingOctree();

        migrateFirst(f, target);

        assertEquals("e0", f.source().getEntity(id));
        assertFalse(f.source().getEntityLocations(id).isEmpty());
        assertFalse(target.containsEntity(id), "no record left");
    }

    @Test
    void anEntityWhoseBoxReachesBelowZeroMovesIntoASpanningTree() {
        var f = fixture(2);
        var id = new LongEntityID(0);
        var bounds = new EntityBounds(new Point3f(-35, -35, -35), new Point3f(3000, 3000, 3000));
        f.source().getEntityManager().setEntityBounds(id, bounds);
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 21,
                                                      EntitySpanningPolicy.withSpanning());

        migrateFirst(f, target);

        assertFalse(target.getEntityLocations(id).isEmpty(), "in a node");
        assertFalse(f.source().containsEntity(id));
    }

    @Test
    void anEntityTakesItsCollisionShapeWithIt() {
        var f = fixture(2);
        var id = new LongEntityID(0);
        var shape = new SphereShape(new Point3f(f.positions().get(id)), 3);
        f.source().setCollisionShape(id, shape);
        // Bounds given after the shape replace the shape's box, and go with the entity as they are
        var bounds = new EntityBounds(f.positions().get(id), 7);
        f.source().getEntityManager().setEntityBounds(id, bounds);

        migrateFirst(f, f.target());

        assertSame(shape, f.target().getCollisionShape(id));
        assertEquals(bounds, f.target().getEntityBounds(id));
    }

    @Test
    void aSourceListenerThatFailsDoesNotSkipTheGhostRebuild() {
        for (Throwable failure : java.util.List.<Throwable>of(new IllegalStateException("listener"),
                                                             new AssertionError("listener"))) {
            var f = fixture(2);
            var id = new LongEntityID(0);
            f.source().getEntityManager().addChangeListener(changed -> {
                if (failure instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) failure;
            });
            var rebuilt = new AtomicInteger();
            var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(id), 0.5);

            try {
                f.balancer().executeMigration(plan, f.trees(), (e, pt) -> pt.set(f.positions().get(e)),
                                              rebuilt::incrementAndGet);
            } catch (AssertionError expected) {
                assertSame(failure, expected);
            }

            assertTrue(f.target().containsEntity(id), "moved: " + failure);
            assertFalse(f.source().containsEntity(id));
            assertEquals(1, rebuilt.get(), "ghosts rebuilt after " + failure);
        }
    }

    @Test
    void migrationPreservesSpanningEntityBoundsAndSpan() {
        // substantive-critic SIG-1/SIG-2: a spanning entity must survive migration as a spanning entity with
        // its bounds intact — not be silently re-created as a point entity by a bounds-less insert.
        var gen = new SequentialLongIDGenerator();
        // Spanning requires a spanning policy (default is SINGLE_NODE_ONLY); adaptive() spans to overlapping cells.
        var policy = com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy.adaptive();
        var source = new Octree<LongEntityID, String>(gen, 10, (byte) 21, policy);
        var target = new Octree<LongEntityID, String>(gen, 10, (byte) 21, policy);
        var id = new LongEntityID(1);
        var center = new Point3f(500, 500, 500);
        byte spanLevel = 15; // fine cells (~64 wide) so a radius-100 entity spans several
        var bounds = new com.hellblazer.luciferase.lucien.entity.EntityBounds(center, 100f);
        source.insert(id, center, spanLevel, "spanning", bounds);
        int sourceSpan = source.getEntitySpanCount(id);

        var trees = new HashMap<Integer, SpatialIndex<MortonKey, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        var ids = new java.util.HashSet<LongEntityID>();
        ids.add(id);
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, ids, 1.0);

        new ForestLoadBalancer<MortonKey, LongEntityID, String>()
            .executeMigration(plan, trees, (eid, pt) -> pt.set(center));

        // EntityBounds has value equality (Luciferase-tzcv), so compare directly.
        assertEquals(bounds, target.getEntityBounds(id), "spanning entity must keep its bounds after migration");
        assertEquals(sourceSpan, target.getEntitySpanCount(id),
                     "spanning entity must keep its span (not collapse to a point)");
        assertTrue(sourceSpan > 1, "precondition: the fixture entity actually spans multiple cells");
    }

    @Test
    void selectionIsDeterministicSfcBlockNotRandom() {
        // createMigrationPlans drives selectEntitiesToMigrate. The prior Collections.shuffle made the selected
        // set random; the SFC-block selection is deterministic. Two identical balancers must pick the same set.
        var a = fixture(200);
        var b = fixture(200);
        a.balancer().collectMetrics(a.trees());
        b.balancer().collectMetrics(b.trees());

        var plansA = a.balancer().createMigrationPlans(a.trees());
        var plansB = b.balancer().createMigrationPlans(b.trees());

        assertFalse(plansA.isEmpty(), "an overloaded source vs empty target must yield a migration plan");
        assertEquals(plansA.get(0).getEntityIds(), plansB.get(0).getEntityIds(),
                     "selection must be deterministic (no random shuffle) across identical inputs");

        // The selected set is the SFC-lowest contiguous block: every selected entity's primary key sorts at or
        // below every non-selected entity's primary key.
        var selected = plansA.get(0).getEntityIds();
        MortonKey maxSelected = selected.stream()
            .map(id -> a.source().getEntityLocations(id).stream().min(java.util.Comparator.naturalOrder()).orElseThrow())
            .max(java.util.Comparator.naturalOrder()).orElseThrow();
        for (var id : a.source().getEntitiesWithPositions().keySet()) {
            if (!selected.contains(id)) {
                var key = a.source().getEntityLocations(id).stream().min(java.util.Comparator.naturalOrder()).orElseThrow();
                assertTrue(key.compareTo(maxSelected) >= 0,
                           "non-selected entity must sort at or above the selected SFC block (contiguous block)");
            }
        }
    }

    @Test
    void ghostRebuildHookRunsOncePerNonEmptyBatch() {
        var f = fixture(10);
        var ids = new java.util.HashSet<LongEntityID>();
        for (int i = 0; i < 5; i++) {
            ids.add(new LongEntityID(i));
        }
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, ids, 0.5);

        var hookRuns = new AtomicInteger();
        f.balancer().executeMigration(plan, f.trees(), (id, pt) -> pt.set(f.positions().get(id)),
                                      hookRuns::incrementAndGet);
        assertEquals(1, hookRuns.get(), "ghost-rebuild hook runs exactly once after a non-empty migration batch");
    }

    @Test
    void ghostRebuildHookDoesNotRunForEmptyBatch() {
        var f = fixture(10);
        // Plan referencing entities that do not exist in the source -> nothing migrates.
        var ids = new java.util.HashSet<LongEntityID>();
        ids.add(new LongEntityID(9999));
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, ids, 0.5);

        var hookRuns = new AtomicInteger();
        f.balancer().executeMigration(plan, f.trees(), (id, pt) -> { }, hookRuns::incrementAndGet);
        assertEquals(0, hookRuns.get(), "hook must not run when no entity actually migrated");
    }

    /** Spanned at a fixed level with nothing split above it, moved to a tree whose policy spans nothing. */
    @Test
    void aSpanTheRootDoesNotReachStaysASpanInTheTarget() {
        var gen = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(gen, 10, (byte) 21, EntitySpanningPolicy.withSpanning());
        var target = new Octree<LongEntityID, String>(gen, 10, (byte) 21, new EntitySpanningPolicy());
        var id = new LongEntityID(1);
        var position = new Point3f(20_000, 100, 100);
        byte level = 10;
        source.insert(id, position, level, "spanning", new EntityBounds(position, 3000f));
        var spanned = source.getEntityLocations(id);
        assertTrue(spanned.size() > 1, "fixture: spans");
        assertFalse(source.isReachedFromRoot(id), "fixture: nothing is split above it");
        var trees = new HashMap<Integer, SpatialIndex<MortonKey, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);

        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(id), 0.5), trees,
        (moved, out) -> out.set(position));

        assertEquals(spanned, target.getEntityLocations(id), "the cells it spanned");
        assertEquals(level, target.getEntityManager().getSpanLevel(id), "and still recorded as spanned there");
    }

    /** The balancer holds on to nothing of an entity it has moved. */
    @Test
    void theContentOfARemovedEntityIsNotHeldByTheBalancer() throws InterruptedException {
        var gen = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(gen, 10, (byte) 21, EntitySpanningPolicy.withSpanning());
        var target = new Octree<LongEntityID, String>(gen, 10, (byte) 21, EntitySpanningPolicy.withSpanning());
        var trees = new HashMap<Integer, SpatialIndex<MortonKey, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        var contents = new java.util.ArrayList<java.lang.ref.WeakReference<String>>();
        var ids = new java.util.HashSet<LongEntityID>();
        for (int i = 0; i < 50; i++) {
            var id = new LongEntityID(i);
            var content = new String("content " + i);
            contents.add(new java.lang.ref.WeakReference<>(content));
            ids.add(id);
            var at = 10_000 * (i + 1);
            source.insert(id, new Point3f(at, 100, 100), LEVEL, content,
                          new EntityBounds(new Point3f(at - 3000, 50, 50), new Point3f(at + 3000, 150, 150)));
        }
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, ids, 0.5), trees,
                                  (id, out) -> out.set(10_000 * (id.getValue() + 1), 100, 100));
        assertEquals(50, target.entityCount(), "fixture: moved");

        ids.forEach(target::removeEntity);

        var deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (contents.stream().anyMatch(content -> content.get() != null) && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(0, contents.stream().filter(content -> content.get() != null).count(), "contents still held");
        // Used after the collections, so that the balancer is not itself collected with what it holds
        assertNotNull(balancer.createMigrationPlans(trees));
    }
}
