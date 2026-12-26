package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every mover of an entity between the trees of a forest, each set up so that one call moves {@link #E}: the four that
 * move one entity (the manager's update, the balancer, the forest's move, the change of level), the forest manager's removal, split and
 * merge, and the adaptive forest's split, sibling merge and pairwise merge.
 *
 * @author hal.hildebrand
 */
final class Movers {

    static final LongEntityID E     = new LongEntityID(4242);
    static final float        SIDE  = 1024;
    static final byte         DEPTH = 20;
    /** The level E is filed at where it starts: a cell 64 wide. */
    static final byte         LEVEL = 15;
    static final Point3f      AT    = new Point3f(100, 100, 100);
    /** Where the manager's update takes E. */
    static final Point3f      TO    = new Point3f(300, 300, 300);

    enum Way {
        MANAGER_UPDATE, BALANCER, FOREST_MOVE, LEVEL_CHANGE, REMOVE_TREE, MANAGER_SPLIT, MANAGER_MERGE, ADAPTIVE_SPLIT,
        ADAPTIVE_SIBLING_MERGE, ADAPTIVE_PAIR_MERGE;

        /** An AdaptiveForest mover holds the forest's hand over lock, so no forest query runs inside it. */
        boolean takesMoves() {
            return this == ADAPTIVE_SPLIT || this == ADAPTIVE_SIBLING_MERGE || this == ADAPTIVE_PAIR_MERGE;
        }
    }

    /**
     * One mover, ready to run.
     *
     * @param source  the index that holds E before the move
     * @param indexes every index of the set up, the ones a split or merge makes included, as they are made
     * @param move    moves E
     * @param arrives where E is once moved
     * @param probe   sets the mover's probe
     */
    record Move(Way way, Forest<MortonKey, LongEntityID, String> forest, Octree<LongEntityID, String> source,
                List<Octree<LongEntityID, String>> indexes, Runnable move, Point3f arrives,
                Consumer<MoveProbe> probe, ForestEntityManager<MortonKey, LongEntityID, String> manager) {

        /** The index that holds E, other than {@code source}: where the move took it. */
        Octree<LongEntityID, String> destination() {
            var holding = indexes.stream().filter(index -> index.containsEntity(E)).toList();
            assertEquals(1, holding.size(), way + ": one tree holds the entity");
            return holding.getFirst();
        }
    }

    private final SequentialLongIDGenerator          ids     = new SequentialLongIDGenerator();
    private final List<Octree<LongEntityID, String>> indexes = new CopyOnWriteArrayList<>();
    private final Consumer<Octree<LongEntityID, String>> instrument;
    private final int                                capacity;
    private       long                               companions = 10_000;
    /** Where the manager's update takes E. */
    private       Point3f                            to               = TO;
    /** Whether the tree E goes to is listed before the one it starts in. */
    private       boolean                            destinationFirst = false;
    /** Whether the forest of one mover, or of the forest manager's, is a hierarchy. */
    private       boolean                            hierarchical     = false;
    /** Whether the balancer's E is filed as an entity manager's insert files it: from the root. */
    private       boolean                            fromRoot         = false;
    /** Whether another writer takes E out of its source as a mover begins to copy it. */
    private       boolean                            removedAsCopied  = false;
    private       boolean                            armed            = false;
    private       boolean                            removed          = false;

    Movers(int capacity, Consumer<Octree<LongEntityID, String>> instrument) {
        this.capacity = capacity;
        this.instrument = instrument;
    }

    Movers() {
        this(10, index -> {
        });
    }

    /** The manager's update takes E to another tree and leaves it where it is, as every other mover does. */
    Movers stayingPut() {
        to = AT;
        return this;
    }

    /** List the tree E goes to before the tree it starts in. */
    Movers destinationFirst() {
        destinationFirst = true;
        return this;
    }

    /** Make the forests of the movers that do not need a particular kind of forest hierarchies. */
    Movers hierarchical() {
        hierarchical = true;
        return this;
    }

    /**
     * File the balancer's E through a {@link ForestEntityManager}, whose insert files from the root, not straight into
     * the index at {@link #LEVEL}.
     */
    Movers filedByAManager() {
        fromRoot = true;
        return this;
    }

    /**
     * Once {@link #arm armed}, E is removed from the index it is being copied from, after the mover has decided to move
     * it and before the copy has read its content. The manager's update and the forest's move then answer false.
     */
    Movers removingAsItIsCopied() {
        removedAsCopied = true;
        return this;
    }

    void arm() {
        armed = true;
    }

    /** Whether the removal has happened. */
    boolean removed() {
        return removed;
    }

    private Forest<MortonKey, LongEntityID, String> forest() {
        return hierarchical ? new HierarchicalForest<>(ids) : new Forest<>();
    }

    private Octree<LongEntityID, String> index() {
        var index = removedAsCopied ? removing() : new Octree<LongEntityID, String>(ids, capacity, DEPTH);
        instrument.accept(index);
        indexes.add(index);
        return index;
    }

    private Octree<LongEntityID, String> removing() {
        return new Octree<LongEntityID, String>(ids, capacity, DEPTH) {
            @Override
            public String getEntity(LongEntityID id) {
                if (armed && !removed && id.equals(E) && readByACopy()) {
                    removed = true;
                    assertTrue(removeEntity(E), "removed");
                }
                return super.getEntity(id);
            }
        };
    }

    private static boolean readByACopy() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                          .walk(frames -> frames.anyMatch(
                          frame -> frame.getDeclaringClass() == EntityCopy.class && frame.getMethodName().equals("of")));
    }

    /**
     * Put entities round {@code at}, in E's cell or next to it, so that an insert there meets a node that fills. At level
     * 0 they split the tree from its root, which a walk from the root then follows down.
     */
    private void crowd(Octree<LongEntityID, String> index, Point3f at, byte level) {
        for (var i = 1; i <= 4; i++) {
            index.insert(new LongEntityID(companions++), new Point3f(at.x + 3 * i, at.y + 5 * i, at.z + 7 * i), level,
                         "c");
        }
    }

    /**
     * Split {@code index} from its root down to the cells round {@code at}. Only the manager's update needs this: it files
     * its copy by a walk from the root, which goes no further than the tree is split. The other eight movers copy an E
     * that its source holds at {@link #LEVEL} below a root that is not split, so not reached from the root, and file it at
     * the level it is held at.
     * <p>
     * A node splits only when what it holds falls in more than one of its children, so points at one spot never split the
     * root: there is a point in a sibling cell for every level on the way, and more than a node holds next to {@code at}.
     */
    private void splitFromTheRootDownTo(Octree<LongEntityID, String> index, Point3f at) {
        var prefill = new ArrayList<Point3f>();
        prefill.add(new Point3f(at.x / 3, at.y, at.z));
        for (var k = 6; k <= DEPTH; k++) {
            prefill.add(new Point3f(at.x + (1 << k), at.y, at.z));
        }
        var near = new ArrayList<LongEntityID>();
        for (var point : prefill) {
            index.insert(new LongEntityID(companions++), point, (byte) 0, "c");
        }
        for (var i = 1; i <= capacity; i++) {
            var id = new LongEntityID(companions++);
            index.insert(id, new Point3f(at.x + 3 * i, at.y + 5 * i, at.z + 7 * i), (byte) 0, "c");
            near.add(id);
        }
        // what the set up is for: a walk from the root to a point near at goes down past cells 256 wide
        assertTrue(index.hasChildren(MortonKey.getRoot()), "the root is split");
        for (var id : near) {
            for (var key : index.getEntityManager().getEntityLocations(id)) {
                assertTrue(key.getLevel() >= 13, "an entry next to " + at + " is filed at " + key);
            }
        }
    }

    Move set(Way way) {
        return switch (way) {
            case MANAGER_UPDATE -> managerUpdate();
            case BALANCER -> balancer();
            case FOREST_MOVE -> forestMove();
            case LEVEL_CHANGE -> levelChange();
            case REMOVE_TREE, MANAGER_MERGE, MANAGER_SPLIT -> forestManager(way);
            case ADAPTIVE_SPLIT, ADAPTIVE_SIBLING_MERGE -> adaptiveSplit(way);
            case ADAPTIVE_PAIR_MERGE -> adaptivePairMerge();
        };
    }

    private Move managerUpdate() {
        var forest = forest();
        var source = index();
        var target = index();
        var first = forest.addTree(destinationFirst ? target : source);
        var second = forest.addTree(destinationFirst ? source : target);
        var sourceId = destinationFirst ? second : first;
        var targetId = destinationFirst ? first : second;
        var manager = new ForestEntityManager<>(forest, ids, to(targetId));
        manager.insertInto(sourceId, E, "content", AT, null);
        source.updateEntity(E, AT, LEVEL);
        splitFromTheRootDownTo(target, to);
        var arrives = to;
        return new Move(Way.MANAGER_UPDATE, forest, source, indexes,
                        () -> assertEquals(!removedAsCopied, manager.updatePosition(E, arrives), "moved"), arrives,
                        p -> forest.probe = p,
                        manager);
    }

    private Move balancer() {
        var forest = forest();
        var source = index();
        var target = index();
        var first = forest.addTree(destinationFirst ? target : source);
        var second = forest.addTree(destinationFirst ? source : target);
        ForestEntityManager<MortonKey, LongEntityID, String> manager = null;
        if (fromRoot) {
            var sourceId = destinationFirst ? second : first;
            manager = new ForestEntityManager<>(forest, ids, to(sourceId));
            manager.insertInto(sourceId, E, "content", AT, null);
        } else {
            source.insert(E, AT, LEVEL, "content");
        }
        crowd(target, AT, LEVEL);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(E), 0);
        return new Move(Way.BALANCER, forest, source, indexes,
                        () -> balancer.executeMigration(plan, Map.of(0, source, 1, target),
                                                        (id, position) -> position.set(AT), () -> {
                                                        }), AT, p -> balancer.probe = p, manager);
    }

    private Move forestMove() {
        var forest = forest();
        var source = index();
        var target = index();
        var first = forest.addTree(destinationFirst ? target : source);
        var second = forest.addTree(destinationFirst ? source : target);
        var sourceId = destinationFirst ? second : first;
        var targetId = destinationFirst ? first : second;
        var manager = new ForestEntityManager<>(forest, ids, to(sourceId));
        manager.insertInto(sourceId, E, "content", AT, null);
        source.updateEntity(E, AT, LEVEL);
        crowd(target, AT, LEVEL);
        return new Move(Way.FOREST_MOVE, forest, source, indexes,
                        () -> assertEquals(!removedAsCopied, forest.moveEntity(E, sourceId, targetId), "moved"), AT,
                        p -> forest.probe = p, manager);
    }

    private Move levelChange() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var source = index();
        var target = index();
        // trees are asked in the order of their names
        var sourceId = forest.addTree(source, level(0, destinationFirst ? "second" : "first"));
        var targetId = forest.addTree(target, level(1, destinationFirst ? "first" : "second"));
        // a level takes its entities into the tree whose bounds hold them, and makes one where none does
        forest.getTree(sourceId).expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), AT));
        forest.getTree(targetId).expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), AT));
        forest.insertAtLevel(E, "content", AT, 0, null);
        source.updateEntity(E, AT, LEVEL);
        crowd(target, AT, LEVEL);
        // 300 from the entity is in the second level's range of distances
        return new Move(Way.LEVEL_CHANGE, forest, source, indexes,
                        () -> forest.updateViewerPosition(new Point3f(400, 100, 100)), AT, p -> forest.probe = p, null);
    }

    private Move forestManager(Way way) {
        var forest = forest();
        var source = index();
        Octree<LongEntityID, String> target = way == Way.MANAGER_SPLIT ? null : index();
        String targetId = null;
        if (target != null && destinationFirst) {
            targetId = forest.addTree(target);
        }
        var sourceId = forest.addTree(source);
        if (target != null) {
            targetId = destinationFirst ? targetId : forest.addTree(target);
            crowd(target, AT, LEVEL);
        }
        var manager = new ForestEntityManager<>(forest, ids, to(sourceId));
        manager.insertInto(sourceId, E, "content", AT, null);
        source.updateEntity(E, AT, LEVEL);
        if (way == Way.MANAGER_SPLIT) {
            crowd(source, AT, LEVEL);
            for (var point : spread(0, 0, 0, SIDE)) {
                source.insert(new LongEntityID(companions++), point, LEVEL, "c");
            }
        }
        var dynamic = new DynamicForestManager<>(forest, manager, this::index);
        var into = targetId;
        Runnable move = switch (way) {
            case REMOVE_TREE -> () -> assertTrue(dynamic.removeTree(sourceId, into), "removed");
            case MANAGER_MERGE -> () -> assertTrue(
            dynamic.mergeTrees(new DynamicForestManager.MergeGroup(List.of(into, sourceId), into)), "merged");
            default -> () -> assertTrue(dynamic.splitTree(forest.getTree(sourceId)), "split");
        };
        return new Move(way, forest, source, indexes, move, AT, p -> forest.probe = p, manager);
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> adaptive(boolean subdivide, boolean merge, int min,
                                                                     int max) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .densityThreshold(Float.MAX_VALUE)
                                                    .minTreeVolume(1.0f)
                                                    .enableAutoSubdivision(subdivide)
                                                    .enableAutoMerging(merge)
                                                    .build();
        var factory = new ForestIndexFactory<LongEntityID, String>() {
            @Override
            public AbstractSpatialIndex<?, LongEntityID, String> create(
            AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
                return index();
            }

            @Override
            public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
                return true;
            }
        };
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config, ids,
                                                                        factory);
        // only the analysis the test runs: not the one the forest runs every ten seconds
        try {
            var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
            field.setAccessible(true);
            ((ScheduledExecutorService) field.get(forest)).shutdownNow();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return forest;
    }

    private String root(AdaptiveForest<MortonKey, LongEntityID, String> forest, Octree<LongEntityID, String> index,
                        float x) {
        var metadata = TreeMetadata.builder()
                                   .name("root")
                                   .treeType(TreeMetadata.TreeType.OCTREE)
                                   .property("initialBounds", new CubicBounds(
                                   new EntityBounds(new Point3f(x, 0, 0), new Point3f(x + SIDE, SIDE, SIDE))))
                                   .build();
        return forest.addTree(index, metadata);
    }

    private void track(AdaptiveForest<MortonKey, LongEntityID, String> forest, String treeId,
                       Octree<LongEntityID, String> index, LongEntityID id, Point3f at) {
        if (!index.containsEntity(id)) {
            index.insert(id, at, LEVEL, "content");
        }
        forest.trackEntityInsertion(treeId, id, at);
    }

    /** A split of a root that holds E and sixteen more; for the sibling merge the split is made and then emptied. */
    private Move adaptiveSplit(Way way) {
        var forest = adaptive(true, way == Way.ADAPTIVE_SIBLING_MERGE, 5, 10);
        var parent = index();
        var parentId = root(forest, parent, 0);
        // an entity manager put E there, and follows it
        var manager = new ForestEntityManager<>(forest, ids, to(parentId));
        manager.insertInto(parentId, E, "content", AT, null);
        parent.updateEntity(E, AT, LEVEL);
        for (var i = 1; i <= 4; i++) {
            track(forest, parentId, parent, new LongEntityID(companions++),
                  new Point3f(AT.x + 3 * i, AT.y + 5 * i, AT.z + 7 * i));
        }
        for (var point : spread(0, 0, 0, SIDE)) {
            track(forest, parentId, parent, new LongEntityID(companions++), point);
        }
        if (way == Way.ADAPTIVE_SPLIT) {
            return new Move(way, forest, parent, indexes, () -> {
                forest.performDensityAnalysis();
                assertTrue(forest.getSubdivisionCount() > 0, "split");
            }, AT, p -> forest.probe = p, manager);
        }
        forest.performDensityAnalysis();
        assertTrue(forest.getSubdivisionCount() > 0, "split");
        Octree<LongEntityID, String> child = null;
        String childId = null;
        for (var treeId : List.copyOf(forest.getTree(parentId).getChildTreeIds())) {
            var index = (Octree<LongEntityID, String>) forest.getTree(treeId).getSpatialIndex();
            if (index.containsEntity(E)) {
                child = index;
                childId = treeId;
            }
            for (var id : List.copyOf(index.getEntitiesWithPositions().keySet())) {
                if (!id.equals(E)) {
                    assertTrue(index.removeEntity(id));
                    forest.trackEntityRemoval(treeId, id);
                }
            }
        }
        // the parent takes the entity back, into cells that already hold others
        var holder = child;
        var holderId = childId;
        for (var i = 1; i <= 3; i++) {
            track(forest, holderId, holder, new LongEntityID(companions++),
                  new Point3f(AT.x + 3 * i, AT.y + 5 * i, AT.z + 7 * i));
        }
        return new Move(way, forest, holder, indexes, () -> {
            forest.performDensityAnalysis();
            assertEquals(1, forest.getTreeCount(), "merged");
        }, AT, p -> forest.probe = p, null);
    }

    private Move adaptivePairMerge() {
        var forest = adaptive(false, true, 1000, 10_000);
        var left = index();
        var right = index();
        var leftId = root(forest, left, 0);
        var rightId = root(forest, right, SIDE);
        track(forest, leftId, left, E, AT);
        for (var i = 1; i <= 4; i++) {
            track(forest, leftId, left, new LongEntityID(companions++),
                  new Point3f(AT.x + 3 * i, AT.y + 5 * i, AT.z + 7 * i));
        }
        track(forest, rightId, right, new LongEntityID(companions++), new Point3f(SIDE + 100, 100, 100));
        return new Move(Way.ADAPTIVE_PAIR_MERGE, forest, left, indexes, () -> {
            forest.performDensityAnalysis();
            assertEquals(1, forest.getTreeCount(), "merged");
        }, AT, p -> forest.probe = p, null);
    }

    /** Two points in each octant of the cube of this edge at this anchor. */
    static List<Point3f> spread(float x, float y, float z, float edge) {
        var points = new ArrayList<Point3f>();
        for (var i = 0; i < 16; i++) {
            points.add(new Point3f(x + (i & 1) * edge / 2 + edge / 8 + (i >> 3),
                                   y + ((i >> 1) & 1) * edge / 2 + edge / 8,
                                   z + ((i >> 2) & 1) * edge / 2 + edge / 8));
        }
        return points;
    }

    static TreeMetadata level(int level) {
        return level(level, "level" + level);
    }

    private static TreeMetadata level(int level, String name) {
        return TreeMetadata.builder()
                           .name(name)
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("hierarchyLevel", level)
                           .build();
    }

    static ForestEntityManager.TreeAssignmentStrategy<MortonKey, LongEntityID, String> to(String treeId) {
        return new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<MortonKey, LongEntityID, String> forest) {
                return treeId;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f position,
                                        Forest<MortonKey, LongEntityID, String> forest) {
                return treeId;
            }
        };
    }
}
