package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.forest.Movers.AT;
import static com.hellblazer.luciferase.lucien.forest.Movers.E;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A forest query that runs while entities move between trees: it reads the trees one at a time, reads the departure
 * notes written while it ran, and reads again the trees that an entity it has not seen may have gone to. Each case moves
 * an entity at a chosen point of the query.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestQueryRunnerTest {

    /** The entity most cases move, and another. */
    private static final LongEntityID F = new LongEntityID(4343);

    /** Where an entity is that no query here matches. */
    private static final Point3f FAR = new Point3f(900, 900, 900);

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private ForestSpatialQueries<MortonKey, LongEntityID, String> queries;

    @AfterEach
    void shutdown() {
        if (queries != null) {
            queries.shutdown();
        }
    }

    private static void elsewhere(Runnable task) {
        CompletableFuture.runAsync(task, body -> MidMove.start("mover", body)).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static <T> String treeOf(Forest<MortonKey, LongEntityID, String> forest, Octree<LongEntityID, String> index) {
        return forest.getAllTrees()
                     .stream()
                     .filter(tree -> tree.getSpatialIndex() == index)
                     .findFirst()
                     .orElseThrow()
                     .getTreeId();
    }

    /** A forest of octrees that queries ask in the order of {@link #index}. */
    private final class Trees {
        final Forest<MortonKey, LongEntityID, String> forest  = new Forest<>();
        final List<Octree<LongEntityID, String>>      index   = new ArrayList<>();
        final List<String>                            ids     = new ArrayList<>();
        /** How often each tree has been about to be read. */
        final Map<String, Integer>                    reads   = new HashMap<>();

        Trees(int count) {
            for (var i = 0; i < count; i++) {
                add(new Octree<>(ForestQueryRunnerTest.this.ids, 10, (byte) 20));
            }
            queries = MidMove.oneThread(forest);
        }

        void add(Octree<LongEntityID, String> octree) {
            var metadata = TreeMetadata.builder().name("r" + index.size()).treeType(TreeMetadata.TreeType.OCTREE).build();
            index.add(octree);
            ids.add(forest.addTree(octree, metadata));
        }

        void insert(int tree, LongEntityID id, Point3f at) {
            index.get(tree).insert(id, at, (byte) 10, "content");
        }

        /** Move the entity by a balancer, on a thread of its own. */
        void move(LongEntityID id, int from, int to) {
            elsewhere(() -> balance(id, from, to, new ForestLoadBalancer<>()));
        }

        void balance(LongEntityID id, int from, int to, ForestLoadBalancer<MortonKey, LongEntityID, String> balancer) {
            var source = index.get(from);
            var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0);
            balancer.executeMigration(plan, Map.of(0, source, 1, index.get(to)),
                                      (moved, position) -> position.set(source.getEntityPosition(moved)), () -> {
                                      });
            assertFalse(source.containsEntity(id), "moved");
        }

        /** The entities within 50 of {@link Movers#AT}. */
        List<LongEntityID> near() {
            return queries.findEntitiesWithinDistance(AT, 50);
        }

        /** Count each read, and hand the probe the tree's place in the order. */
        void probe(Probe probe) {
            forest.queryProbe = new QueryProbe() {
                private int round;

                @Override
                public void beforeLock(String treeId) {
                    reads.merge(treeId, 1, Integer::sum);
                    probe.beforeLock(ids.indexOf(treeId), round);
                }

                @Override
                public void judged(String treeId) {
                    probe.judged(ids.indexOf(treeId), round);
                }

                @Override
                public void afterUnlock(String treeId) {
                    probe.afterUnlock(ids.indexOf(treeId), round);
                }

                @Override
                public void searched(String treeId) {
                    probe.searched(ids.indexOf(treeId));
                }

                @Override
                public void walked(int number) {
                    round = number;
                }

                @Override
                public void scanned(int number) {
                    probe.scanned(number);
                }
            };
        }

        int readsOf(int tree) {
            return reads.getOrDefault(ids.get(tree), 0);
        }
    }

    /** What a case does at a point of the query; {@code round} is 0 while the trees are read the first time. */
    private interface Probe {
        default void beforeLock(int tree, int round) {
        }

        default void judged(int tree, int round) {
        }

        default void afterUnlock(int tree, int round) {
        }

        default void searched(int tree) {
        }

        default void scanned(int round) {
        }
    }

    /** Once, whatever calls it again. */
    private static Runnable once(Runnable action) {
        var done = new AtomicBoolean();
        return () -> {
            if (done.compareAndSet(false, true)) {
                action.run();
            }
        };
    }

    private static void assertOnce(List<LongEntityID> found, LongEntityID id) {
        assertEquals(1, Collections.frequency(found, id), id + " in " + found);
    }

    static Stream<Arguments> moversAndQueries() {
        return Arrays.stream(Movers.Way.values())
                     .filter(way -> !way.takesMoves())
                     .flatMap(way -> Stream.of(true, false)
                                           .flatMap(destinationFirst -> Arrays.stream(MidMove.Query.values())
                                                                              .map(query -> Arguments.of(way,
                                                                                                         destinationFirst,
                                                                                                         query))));
    }

    /**
     * T1: the whole move is made when the query is about to read the tree the entity is in, the tree it goes to read
     * already or not yet.
     */
    @ParameterizedTest
    @MethodSource("moversAndQueries")
    void aMoveMadeBeforeTheSourceIsReadIsFollowed(Movers.Way way, boolean destinationFirst, MidMove.Query query) {
        var fixture = new Movers().stayingPut();
        if (destinationFirst) {
            fixture.destinationFirst();
        }
        var set = fixture.set(way);
        var forest = set.forest();
        queries = MidMove.oneThread(forest);
        var source = treeOf(forest, set.source());
        var order = new ArrayList<String>();
        var move = once(() -> elsewhere(set.move()));
        forest.queryProbe = new QueryProbe() {
            @Override
            public void beforeLock(String treeId) {
                order.add(treeId);
                if (treeId.equals(source)) {
                    move.run();
                }
            }
        };

        var found = query.ask(forest, queries, AT);

        assertFalse(set.source().containsEntity(E), "the entity moved during the query");
        assertOnce(found, E);
    }

    /** T1, the movers that hold the hand over lock: the note is written while the source still holds the entity. */
    @ParameterizedTest
    @EnumSource(value = Movers.Way.class, names = { "ADAPTIVE_SPLIT", "ADAPTIVE_SIBLING_MERGE",
                                                    "ADAPTIVE_PAIR_MERGE" })
    void aHandOverNotesEachDepartureBeforeItTakesTheEntityOut(Movers.Way way) {
        var set = new Movers().set(way);
        var forest = set.forest();
        var cursor = forest.departures.tail();
        var seen = new AtomicBoolean();
        set.probe().accept(new MoveProbe() {
            @Override
            public void noted() {
                for (var note = cursor.next; note != null; note = note.next) {
                    if (note.id.equals(E) && seen.compareAndSet(false, true)) {
                        assertTrue(set.source().containsEntity(E), "noted while the source holds it");
                    }
                }
            }
        });

        set.move().run();

        assertTrue(seen.get(), "the departure was noted");
    }

    /** T2: the mover has taken the entity out and stops there: the note is written by then. */
    @Test
    void theNoteIsWrittenBeforeTheEntityIsTakenOut() throws Exception {
        var trees = new Trees(2);
        trees.insert(1, E, AT);
        var removed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.probe = new MoveProbe() {
            @Override
            public void removed() {
                removed.countDown();
                await(resume);
            }
        };
        var mover = new AtomicReference<Thread>();
        var move = once(() -> {
            mover.set(MidMove.start("mover", () -> trees.balance(E, 1, 0, balancer)));
            await(removed);
        });
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 1) {
                    move.run();
                }
            }
        });

        var found = trees.near();
        resume.countDown();
        MidMove.finish(mover.get());

        assertOnce(found, E);
    }

    /**
     * T2 for the other movers of one entity, the manager's update and the change of level: each has noted the move by
     * the time it has taken the entity out.
     */
    @ParameterizedTest
    @EnumSource(value = Movers.Way.class, names = { "MANAGER_UPDATE", "FOREST_MOVE", "LEVEL_CHANGE" })
    void aMoverOfOneEntityWritesItsNoteBeforeItTakesItOut(Movers.Way way) throws Exception {
        // the destination is listed first, so it has been read when the source is about to be
        var set = new Movers().stayingPut().destinationFirst().set(way);
        var sourceId = set.forest()
                          .getAllTrees()
                          .stream()
                          .filter(tree -> tree.getSpatialIndex() == set.source())
                          .findFirst()
                          .orElseThrow()
                          .getTreeId();
        var removed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        set.probe().accept(new MoveProbe() {
            @Override
            public void removed() {
                removed.countDown();
                await(resume);
            }
        });
        var mover = new AtomicReference<Thread>();
        var move = once(() -> {
            mover.set(MidMove.start("mover", set.move()));
            await(removed);
        });
        set.forest().queryProbe = new QueryProbe() {
            @Override
            public void beforeLock(String treeId) {
                if (treeId.equals(sourceId)) {
                    move.run();
                }
            }
        };
        queries = MidMove.oneThread(set.forest());

        var found = queries.findEntitiesWithinDistance(AT, 50);
        resume.countDown();
        MidMove.finish(mover.get());

        assertOnce(found, E);
    }

    /** T3: the query reads the destination while the mover stands at the note, then the source once the mover is done. */
    @Test
    void theNoteIsWrittenOnceTheCopyIsMade() throws Exception {
        var trees = new Trees(2);
        trees.insert(1, E, AT);
        var noted = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.probe = new MoveProbe() {
            @Override
            public void noted() {
                noted.countDown();
                await(resume);
            }
        };
        var mover = MidMove.start("mover", () -> trees.balance(E, 1, 0, balancer));
        await(noted);
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 1) {
                    resume.countDown();
                    try {
                        MidMove.finish(mover);
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }
            }
        });

        var found = trees.near();

        assertOnce(found, E);
    }

    /** T4: the entity moves on again after the notes have been read, before its tree is read again. */
    @Test
    void anEntityThatMovesOnAfterTheNotesAreReadIsFollowedAgain() {
        var trees = new Trees(3); // D, E, S
        trees.insert(2, E, AT);
        var first = once(() -> trees.move(E, 2, 0));
        var second = once(() -> trees.move(E, 0, 1));
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    first.run();
                }
            }

            @Override
            public void scanned(int round) {
                second.run();
            }
        });

        assertOnce(trees.near(), E);
    }

    /** T5: two moves in a row before the source is read, the first into a tree the query has read. */
    @Test
    void allTheNotesOfAnEntityDecideWhetherItIsSettled() {
        var trees = new Trees(3); // E, D, S
        trees.insert(2, E, AT);
        var move = once(() -> {
            trees.move(E, 2, 1);
            trees.move(E, 1, 0);
        });
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    move.run();
                }
            }
        });

        assertOnce(trees.near(), E);
    }

    /** T6: a split takes the entity into a tree made after the trees were listed. */
    @ParameterizedTest
    @EnumSource(MidMove.Query.class)
    void anEntitySplitAwayOnceTheTreesAreListedIsFollowed(MidMove.Query query) {
        var set = new Movers().set(Movers.Way.MANAGER_SPLIT);
        var forest = set.forest();
        queries = MidMove.oneThread(forest);
        var move = once(() -> elsewhere(set.move()));
        forest.queryProbe = new QueryProbe() {
            @Override
            public void listed() {
                move.run();
            }
        };

        var found = query.ask(forest, queries, AT);

        assertFalse(set.source().containsEntity(E), "the entity moved during the query");
        assertOnce(found, E);
    }

    /** The queries of a hierarchy, each aimed at an entity at {@link Movers#AT}. */
    enum LevelQuery {
        CURRENT_LOD, ALL_LEVELS, PROGRESSIVE, ADAPTIVE, NEAREST;

        List<LongEntityID> ask(HierarchicalForest<MortonKey, LongEntityID, String> forest) {
            return this == NEAREST ? forest.hierarchicalKNN(AT, 1) : forest.hierarchicalQuery(AT, 1,
                                                                                               HierarchicalForest.QueryMode.valueOf(
                                                                                               name()));
        }
    }

    static Stream<Arguments> moversAndLevelQueries() {
        return Arrays.stream(Movers.Way.values())
                     .filter(way -> !way.takesMoves())
                     .flatMap(way -> Arrays.stream(LevelQuery.values())
                                           // the entity leaves its level, so only a query of every level holds it
                                           .filter(query -> way != Movers.Way.LEVEL_CHANGE
                                           || query == LevelQuery.ALL_LEVELS || query == LevelQuery.NEAREST)
                                           .map(query -> Arguments.of(way, query)));
    }

    /** T1 for a hierarchy's queries. */
    @ParameterizedTest
    @MethodSource("moversAndLevelQueries")
    void aLevelQueryFollowsAMoveMadeBeforeTheSourceIsRead(Movers.Way way, LevelQuery query) {
        var set = new Movers().stayingPut().hierarchical().set(way);
        var forest = (HierarchicalForest<MortonKey, LongEntityID, String>) set.forest();
        var source = treeOf(forest, set.source());
        var move = once(() -> elsewhere(set.move()));
        forest.queryProbe = new QueryProbe() {
            @Override
            public void beforeLock(String treeId) {
                if (treeId.equals(source)) {
                    move.run();
                }
            }
        };
        // the entity is in the level that the viewer's distance to it asks for
        forest.updateViewerPosition(AT);

        var found = query.ask(forest);

        assertFalse(set.source().containsEntity(E), "the entity moved during the query");
        assertOnce(found, E);
    }

    /** A hierarchy of one level below the first, its viewer in that level's range of distances from {@link Movers#AT}. */
    private HierarchicalForest<MortonKey, LongEntityID, String> secondLevel(List<Octree<LongEntityID, String>> trees,
                                                                            int count) {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        forest.updateViewerPosition(new Point3f(AT.x + 300, AT.y, AT.z));
        for (var i = 0; i < count; i++) {
            var tree = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
            trees.add(tree);
            forest.addTree(tree, Movers.level(1));
        }
        return forest;
    }

    /** U10: the pieces of a split tree are of its level, so a query of that level finds what went into them. */
    @ParameterizedTest
    @EnumSource(value = Movers.Way.class, names = { "MANAGER_SPLIT" })
    void aQueryOfALevelFindsWhatASplitOfItsTreeMoved(Movers.Way way) {
        for (var during : new boolean[] { false, true }) {
            var indexes = new ArrayList<Octree<LongEntityID, String>>();
            var forest = secondLevel(indexes, 1);
            var source = indexes.getFirst();
            source.insert(E, AT, (byte) 15, "content");
            for (var point : Movers.spread(0, 0, 0, Movers.SIDE)) {
                source.insert(new LongEntityID(ids.generateID().getValue() + 100_000), point, (byte) 15, "c");
            }
            var dynamic = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, ids),
                                                     () -> new Octree<LongEntityID, String>(ids, 10, (byte) 20));
            var tree = forest.getAllTrees().getFirst();
            tree.expandGlobalBounds(new com.hellblazer.luciferase.lucien.entity.EntityBounds(
            new Point3f(0, 0, 0), new Point3f(Movers.SIDE, Movers.SIDE, Movers.SIDE)));
            var split = once(() -> elsewhere(() -> assertTrue(dynamic.splitTree(tree), "split")));
            if (during) {
                forest.queryProbe = new QueryProbe() {
                    @Override
                    public void listed() {
                        split.run();
                    }
                };
            } else {
                split.run();
            }

            var found = LevelQuery.CURRENT_LOD.ask(forest);

            assertFalse(source.containsEntity(E), "split");
            assertOnce(found, E);
        }
    }

    /** T7 for a level: the tree the entity went to is removed, and its level forgotten, before the query looks. */
    @Test
    void aLevelQueryFollowsOnFromATreeWhoseLevelIsForgotten() {
        var indexes = new ArrayList<Octree<LongEntityID, String>>();
        var forest = secondLevel(indexes, 3); // E, D, S in the order a level query asks them
        var treeIds = indexes.stream().map(index -> treeOf(forest, index)).toList();
        indexes.get(2).insert(E, AT, (byte) 15, "content");
        var dynamic = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, ids),
                                                 () -> new Octree<LongEntityID, String>(ids));
        var move = once(() -> elsewhere(() -> {
            var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(E), 0);
            new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
            plan, Map.of(0, indexes.get(2), 1, indexes.get(1)), (id, position) -> position.set(AT), () -> {
            });
        }));
        var remove = once(() -> elsewhere(
        () -> assertTrue(dynamic.removeTree(treeIds.get(1), treeIds.get(0)), "removed")));
        forest.queryProbe = new QueryProbe() {
            @Override
            public void beforeLock(String treeId) {
                if (treeId.equals(treeIds.get(2))) {
                    move.run();
                }
            }

            @Override
            public void walked(int round) {
                remove.run();
            }
        };

        var found = LevelQuery.CURRENT_LOD.ask(forest);

        assertTrue(indexes.get(0).containsEntity(E), "both moves were made");
        assertOnce(found, E);
    }

    /** T7: the tree the entity went to is removed before it is read again. */
    @Test
    void anEntityWhoseNewTreeIsRemovedIsFollowedOn() {
        var trees = new Trees(3); // E, D, S
        trees.insert(2, E, AT);
        var dynamic = new DynamicForestManager<>(trees.forest, new ForestEntityManager<>(trees.forest, ids),
                                                 () -> new Octree<LongEntityID, String>(ids));
        var first = once(() -> trees.move(E, 2, 1));
        var remove = once(() -> elsewhere(
        () -> assertTrue(dynamic.removeTree(trees.ids.get(1), trees.ids.get(0)), "removed")));
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    first.run();
                }
            }

            @Override
            public void scanned(int round) {
                remove.run();
            }
        });

        assertOnce(trees.near(), E);
    }

    /** T8: the entity arrives in a tree just after it was read. */
    @Test
    void aMoveIntoATreeJustReadIsFollowed() {
        var trees = new Trees(2); // D, S
        trees.insert(1, E, AT);
        var move = once(() -> trees.move(E, 1, 0));
        trees.probe(new Probe() {
            @Override
            public void afterUnlock(int tree, int round) {
                if (tree == 0) {
                    move.run();
                }
            }
        });

        assertOnce(trees.near(), E);
    }

    /**
     * T9: two movers can note their departures in the other order from the one they copied in. Their steps are made here
     * one by one: the second move, out of D, is noted before the first, into D.
     */
    @Test
    void theOrderOfTheNotesDoesNotMatter() {
        var trees = new Trees(3); // D, E, S
        trees.insert(2, E, AT);
        var d = trees.index.get(0);
        var e = trees.index.get(1);
        var s = trees.index.get(2);
        var move = once(() -> {
            d.insert(E, AT, (byte) 10, "content"); // the first mover's copy
            e.insert(E, AT, (byte) 10, "content"); // the second's
            Forest.depart(E, d, e, AT, null);
            d.removeEntity(E);
            Forest.depart(E, s, d, AT, null);
            s.removeEntity(E);
        });
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    move.run();
                }
            }
        });

        assertOnce(trees.near(), E);
    }

    /** T10: no read of the destination sees half a copy. */
    @Test
    void aCopyIsReadWholeOrNotAtAll() throws Exception {
        var trees = new Trees(2);
        trees.insert(1, E, AT);
        var source = trees.index.get(1);
        var destination = trees.index.get(0);
        var box = new com.hellblazer.luciferase.lucien.entity.EntityBounds(new Point3f(98, 98, 98),
                                                                          new Point3f(200, 102, 102));
        var shape = new com.hellblazer.luciferase.lucien.collision.SphereShape(AT, 5);
        source.setCollisionShape(E, shape);
        source.getEntityManager().setEntityBounds(E, box);
        var filed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.probe = new MoveProbe() {
            @Override
            public void filed(com.hellblazer.luciferase.lucien.AbstractSpatialIndex<?, ?, ?> into,
                              com.hellblazer.luciferase.lucien.entity.EntityID id) {
                filed.countDown();
                await(resume);
            }
        };
        var mover = MidMove.start("mover", () -> trees.balance(E, 1, 0, balancer));
        await(filed);
        var read = TreeGates.lockOf(destination).readLock();
        var readable = read.tryLock();
        if (readable) {
            read.unlock();
        }
        resume.countDown();
        MidMove.finish(mover);

        assertFalse(readable, "the destination is held until the copy is whole");
        assertEquals(box.getMax(), destination.getEntityBounds(E).getMax());
        assertEquals(shape, destination.getCollisionShape(E));
    }

    /** T11: nothing a search lists is taken away before the query has read its position. */
    @Test
    void theSearchAndTheReadOfPositionsAreOneRead() throws Exception {
        var trees = new Trees(1);
        var positions = new ArrayList<LongEntityID>();
        for (var i = 0; i < 3; i++) {
            var id = new LongEntityID(i);
            trees.insert(0, id, new Point3f(AT.x + 10 * i, AT.y, AT.z));
            positions.add(id);
        }
        var index = trees.index.get(0);
        var remover = new AtomicReference<Thread>();
        var holds = new AtomicReference<Integer>();
        trees.probe(new Probe() {
            @Override
            public void searched(int tree) {
                holds.set(((ReentrantReadWriteLock) TreeGates.lockOf(index)).getReadHoldCount());
                var thread = MidMove.start("remover", () -> index.removeEntity(positions.get(0)));
                remover.set(thread);
                MidMove.awaitDoneOrBlocked(thread);
            }
        });

        var found = queries.findKNearestNeighbors(AT, 2, Float.MAX_VALUE);
        MidMove.finish(remover.get());

        assertTrue(holds.get() > 0, "the tree is read locked while it is searched");
        assertEquals(positions.subList(0, 2), found);
    }

    /**
     * T12: once the query is reading again, entities it was never looking for move about: no tree is read more than
     * twice.
     */
    @Test
    void entitiesTheQueryIsNotLookingForDoNotKeepItGoing() {
        var trees = new Trees(3); // D, E, S
        trees.insert(2, E, AT);
        var others = new ArrayList<List<LongEntityID>>();
        for (var tree = 0; tree < 2; tree++) {
            var held = new ArrayList<LongEntityID>();
            for (var i = 0; i < 30; i++) {
                var id = new LongEntityID(1000 * (tree + 1) + i);
                trees.insert(tree, id, new Point3f(FAR.x + i, FAR.y, FAR.z));
                held.add(id);
            }
            others.add(held);
        }
        var move = once(() -> trees.move(E, 2, 0));
        var moved = new java.util.concurrent.atomic.AtomicInteger();
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    move.run();
                }
                if (round > 0 && tree < 2 && moved.get() < 50 && !others.get(tree).isEmpty()) {
                    moved.incrementAndGet();
                    var id = others.get(tree).removeLast();
                    others.get(1 - tree).addFirst(id);
                    trees.move(id, tree, 1 - tree);
                }
            }
        });

        assertOnce(trees.near(), E);
        assertTrue(moved.get() > 0, "something moved while the query read again");
        for (var tree = 0; tree < 3; tree++) {
            assertTrue(trees.readsOf(tree) <= 2, "tree " + tree + " read " + trees.readsOf(tree) + " times");
        }
    }

    /** T14: a tree read again is searched no farther than the k-th nearest already found. */
    @Test
    void aTreeReadAgainIsSearchedNoFartherThanNeedBe() {
        var searched = new ArrayList<Float>();
        var trees = new Trees(0);
        trees.add(new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public List<LongEntityID> kNearestNeighbors(Point3f point, int k, float maxDistance) {
                searched.add(maxDistance);
                return super.kNearestNeighbors(point, k, maxDistance);
            }
        });
        trees.add(new Octree<>(ids, 10, (byte) 20));
        trees.insert(0, F, new Point3f(AT.x + 5, AT.y, AT.z));
        trees.insert(1, E, new Point3f(AT.x + 1, AT.y, AT.z));
        var move = once(() -> trees.move(E, 1, 0));
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 1) {
                    move.run();
                }
            }
        });

        var found = queries.findKNearestNeighbors(AT, 1, Float.MAX_VALUE);

        assertEquals(List.of(E), found);
        assertEquals(List.of(Float.MAX_VALUE, Math.nextUp(5.0f)), searched);
    }

    /**
     * A tree with nothing the query may reach is skipped, neither locked nor searched. One that an entity then moves to,
     * which grows what it may answer, is judged again from what it holds by then: the move is made as the tree it leaves
     * is about to be read.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aTreeSkippedThatAnEntityThenMovesIntoIsJudgedAgain(boolean region) {
        var trees = new Trees(2);
        Supplier<List<LongEntityID>> ask = region ? () -> trees.forest.findEntitiesInRegion(
        new Spatial.Cube(50, 50, 50, 100)) : trees::near;
        // the destination is the tree this query reads first, the source the one it reads next
        var order = new ArrayList<Integer>();
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                order.add(tree);
            }
        });
        ask.get();
        var destination = order.get(0).intValue();
        var source = order.get(1).intValue();
        trees.reads.clear();
        trees.insert(destination, F, FAR);
        trees.insert(source, E, new Point3f(AT.x + 1, AT.y, AT.z));
        var move = once(() -> trees.move(E, source, destination));
        var searched = new ArrayList<Integer>();
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == source) {
                    move.run();
                }
            }

            @Override
            public void searched(int tree) {
                searched.add(tree);
            }
        });

        var found = ask.get();

        assertEquals(List.of(E), found);
        assertEquals(2, trees.readsOf(destination), "the destination is judged twice");
        assertEquals(List.of(destination), searched, "and searched once it may answer: the source is empty by then");
    }

    /** A move made once a tree has been judged, and before the read of it ends, is followed to it. */
    @Test
    void aMoveMadeAsSoonAsATreeIsSkippedIsFollowedIntoIt() {
        var trees = new Trees(2); // D, S
        trees.insert(0, F, FAR);
        trees.insert(1, E, new Point3f(AT.x + 1, AT.y, AT.z));
        var move = once(() -> trees.move(E, 1, 0));
        trees.probe(new Probe() {
            @Override
            public void judged(int tree, int round) {
                if (tree == 0) {
                    move.run();
                }
            }
        });

        assertEquals(List.of(E), trees.near());
    }

    /**
     * Three trees asked in order: one with an entity no query here matches or ranks first, an empty one, and the one
     * holding {@code E}, which moves into the empty one once that has been judged to hold nothing.
     */
    private Trees movedIntoAnEmptyTreeJustJudged() {
        var trees = new Trees(3); // F's, D, S
        trees.insert(0, F, new Point3f(AT.x + 30, AT.y, AT.z));
        trees.insert(2, E, AT);
        var move = once(() -> trees.move(E, 2, 1));
        trees.probe(new Probe() {
            @Override
            public void judged(int tree, int round) {
                if (tree == 1) {
                    move.run();
                }
            }
        });
        return trees;
    }

    /**
     * The departure notes are marked before a tree is judged: a tree judged to hold nothing, and moved into before its
     * read ends, is read again.
     */
    @ParameterizedTest
    @EnumSource(MidMove.Query.class)
    void aMoveIntoAnEmptyTreeJustJudgedIsFollowed(MidMove.Query query) {
        var trees = movedIntoAnEmptyTreeJustJudged();

        var found = query.ask(trees.forest, queries, AT);

        assertFalse(trees.index.get(2).containsEntity(E), "moved");
        assertOnce(found, E);
    }

    /** The same for a nearest neighbor query with a limit, which leaves a tree unlocked by its distance. */
    @Test
    void aMoveIntoAnEmptyTreeJustJudgedIsFollowedWithinALimit() {
        var trees = movedIntoAnEmptyTreeJustJudged();

        var found = queries.findKNearestNeighbors(AT, 5, 5);

        assertFalse(trees.index.get(2).containsEntity(E), "moved");
        assertEquals(List.of(E), found);
    }

    /** The same for the level queries, the three trees one to a level. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aLevelQueryFollowsAMoveIntoAnEmptyTreeJustJudged(boolean nearest) {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var index = new ArrayList<Octree<LongEntityID, String>>();
        var trees = new ArrayList<String>();
        for (var level = 0; level < 3; level++) {
            var octree = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
            index.add(octree);
            trees.add(forest.addTree(octree, TreeMetadata.builder()
                                                         .name("l" + level)
                                                         .treeType(TreeMetadata.TreeType.OCTREE)
                                                         .property("hierarchyLevel", level)
                                                         .build()));
        }
        index.get(0).insert(F, new Point3f(AT.x + 30, AT.y, AT.z), (byte) 10, "content");
        index.get(2).insert(E, AT, (byte) 10, "content");
        var move = once(() -> elsewhere(() -> assertTrue(forest.moveEntity(E, trees.get(2), trees.get(1)), "moved")));
        forest.queryProbe = new QueryProbe() {
            @Override
            public void judged(String treeId) {
                if (treeId.equals(trees.get(1))) {
                    move.run();
                }
            }
        };

        var found = nearest ? forest.hierarchicalKNN(AT, 1)
                            : forest.hierarchicalQuery(AT, 5, HierarchicalForest.QueryMode.ALL_LEVELS);

        assertFalse(index.get(2).containsEntity(E), "moved");
        assertEquals(List.of(E), found);
    }

    /**
     * T15: a tree read again that holds the entity has judged it, whether or not it matches. It matches nothing here,
     * while its tree may still hold an answer: the box around that tree's two positions comes within the radius, and
     * neither position does.
     */
    @Test
    void anEntityATreeReadAgainHoldsIsNotLookedForFurther() {
        var trees = new Trees(3); // D, E, S
        trees.insert(0, F, new Point3f(AT.x + 60, AT.y, AT.z));
        trees.insert(2, E, new Point3f(AT.x + 40, AT.y + 40, AT.z));
        var first = once(() -> trees.move(E, 2, 0));
        var second = once(() -> trees.move(E, 0, 1));
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    first.run();
                }
            }

            @Override
            public void afterUnlock(int tree, int round) {
                if (tree == 0 && round == 1) {
                    second.run();
                }
            }
        });

        assertEquals(List.of(), trees.near());
        assertTrue(trees.index.get(1).containsEntity(E), "both moves were made");
        assertEquals(List.of(2, 1, 1), List.of(trees.readsOf(0), trees.readsOf(1), trees.readsOf(2)));
    }

    /** An entity the query has found is not looked for, wherever a note says it has gone. */
    @Test
    void anEntityAlreadyFoundIsNotLookedFor() throws Exception {
        var trees = new Trees(2);
        trees.insert(1, E, AT);
        var noted = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.probe = new MoveProbe() {
            @Override
            public void noted() {
                noted.countDown();
                await(resume);
            }
        };
        var mover = new AtomicReference<Thread>();
        var move = once(() -> {
            mover.set(MidMove.start("mover", () -> trees.balance(E, 1, 0, balancer)));
            await(noted);
        });
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 1) {
                    move.run();
                }
            }
        });

        var found = trees.near();
        resume.countDown();
        MidMove.finish(mover.get());

        assertOnce(found, E);
        assertEquals(1, trees.readsOf(0), "the tree it went to is not read again");
    }

    /** T16: finding one entity says nothing about another. */
    @Test
    void oneEntityFoundDoesNotEndTheSearchForAnother() {
        var trees = new Trees(3); // D, E, S
        trees.insert(2, E, AT);
        trees.insert(2, F, new Point3f(AT.x + 1, AT.y, AT.z));
        var both = once(() -> {
            trees.move(E, 2, 0);
            trees.move(F, 2, 0);
        });
        var on = once(() -> trees.move(F, 0, 1));
        trees.probe(new Probe() {
            @Override
            public void beforeLock(int tree, int round) {
                if (tree == 2) {
                    both.run();
                }
                if (tree == 0 && round == 1) {
                    on.run();
                }
            }
        });

        var found = trees.near();

        assertOnce(found, E);
        assertOnce(found, F);
    }
}
