package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Entities move between the trees of a forest while it is queried, each entity moved by one writer: a load balancer
 * moves one half and an entity manager the other. Every query of the whole space holds every entity once.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestMoversSeededTest {

    private static final int   TREES = 4;
    private static final int   EACH  = 150;
    private static final int   MOVES = 1500;
    private static final float SIDE  = 1024;

    private static Point3f anywhere(Random random) {
        return new Point3f(1 + random.nextFloat() * (SIDE - 2), 1 + random.nextFloat() * (SIDE - 2),
                           1 + random.nextFloat() * (SIDE - 2));
    }

    @Test
    void everyQueryOfTheWholeSpaceHoldsEveryEntityOnce() throws Exception {
        var ids = new SequentialLongIDGenerator();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var indexes = new ArrayList<Octree<LongEntityID, String>>();
        var treeIds = new ArrayList<String>();
        for (var i = 0; i < TREES; i++) {
            var index = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
            indexes.add(index);
            treeIds.add(forest.addTree(index));
        }
        // the manager keeps an entity in the tree of its quarter of the space
        var manager = new ForestEntityManager<MortonKey, LongEntityID, String>(
        forest, ids, new ForestEntityManager.TreeAssignmentStrategy<>() {
            private String quarter(Point3f position) {
                return treeIds.get((position.x < SIDE / 2 ? 0 : 1) + (position.y < SIDE / 2 ? 0 : 2));
            }

            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<MortonKey, LongEntityID, String> in) {
                return quarter(position);
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f position,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return quarter(position);
            }
        });
        var seeded = new Random(20_261_226L);
        var all = new HashSet<LongEntityID>();
        var balanced = new ArrayList<LongEntityID>();
        var balancedAt = new ArrayList<Integer>();
        for (var i = 0; i < EACH; i++) {
            var managed = new LongEntityID(i);
            manager.insert(managed, "managed", anywhere(seeded), null);
            var moved = new LongEntityID(10_000 + i);
            var tree = seeded.nextInt(TREES);
            var at = anywhere(seeded);
            indexes.get(tree).insert(moved, at, (byte) 10, "balanced");
            forest.getTree(treeIds.get(tree)).expandGlobalBounds(new EntityBounds(at, at));
            balanced.add(moved);
            balancedAt.add(tree);
            all.add(managed);
            all.add(moved);
        }
        for (var tree : forest.getAllTrees()) {
            tree.expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(SIDE, SIDE, SIDE)));
        }

        var failure = new AtomicReference<Throwable>();
        var running = new AtomicInteger(2);
        var movedAcross = new AtomicInteger();
        var balancing = new Thread(() -> {
            try {
                var random = new Random(1);
                var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
                for (var i = 0; i < MOVES; i++) {
                    var which = random.nextInt(EACH);
                    var from = balancedAt.get(which);
                    var to = (from + 1 + random.nextInt(TREES - 1)) % TREES;
                    var source = indexes.get(from);
                    var id = balanced.get(which);
                    balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0),
                                              Map.of(0, source, 1, indexes.get(to)),
                                              (moved, position) -> position.set(source.getEntityPosition(moved)));
                    balancedAt.set(which, to);
                }
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            } finally {
                running.decrementAndGet();
            }
        }, "balancer");
        var updating = new Thread(() -> {
            try {
                var random = new Random(2);
                for (var i = 0; i < MOVES; i++) {
                    var id = new LongEntityID(random.nextInt(EACH));
                    var from = manager.getEntityLocation(id).getTreeId();
                    manager.updatePosition(id, anywhere(random));
                    if (!manager.getEntityLocation(id).getTreeId().equals(from)) {
                        movedAcross.incrementAndGet();
                    }
                }
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            } finally {
                running.decrementAndGet();
            }
        }, "manager");

        var queries = new ForestSpatialQueries<>(forest);
        try {
            var centre = new Point3f(SIDE / 2, SIDE / 2, SIDE / 2);
            var whole = new Spatial.Cube(0, 0, 0, SIDE);
            balancing.setDaemon(true);
            updating.setDaemon(true);
            balancing.start();
            updating.start();
            var rounds = 0;
            do {
                assertHoldsEachOnce(all, forest.findEntitiesInRegion(whole), "region");
                assertHoldsEachOnce(all, queries.findEntitiesWithinDistance(centre, 2 * SIDE), "within distance");
                assertHoldsEachOnce(all, queries.findKNearestNeighbors(centre, 4 * EACH, Float.MAX_VALUE), "nearest");
                rounds++;
            } while (running.get() > 0 && failure.get() == null);
            MidMove.finish(balancing, updating);
            assertNull(failure.get());
            assertTrue(rounds > 0 && movedAcross.get() > 0, "moves crossed trees while queries ran");
        } finally {
            queries.shutdown();
        }
    }

    private static void assertHoldsEachOnce(Set<LongEntityID> all, List<LongEntityID> found, String query) {
        var twice = found.stream().filter(id -> Collections.frequency(found, id) > 1).distinct().toList();
        var missing = new HashSet<>(all);
        found.forEach(missing::remove);
        assertEquals("missing [], twice []", "missing " + missing + ", twice " + twice, query);
    }
}
