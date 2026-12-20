package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2), Test Plan scenario 5: an entity's record (position, velocity, type,
 * sensing radius) moves whole through a split, a collapse and a merge, and comes back whole on every
 * rollback path, including the executor's late rollback, which runs after a split or collapse has changed
 * the grid and until now restored only the accountant.
 * <p>
 * Every entity carries its own velocity, a type and a sensing radius, so a record that is rebuilt from
 * (id, position, content) shows up as a zero velocity or a zero radius. Failures are injected through
 * {@link ScriptedAccountant}: the n-th accountant move refuses, or the n-th validation fails.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class EntityRecordMovesWholeTest {

    private static final int ENTITIES = 48;

    private TetreeBubbleGrid grid;
    private ScriptedAccountant accountant;
    private TopologyMetrics metrics;
    private TopologyExecutor executor;
    private EnhancedBubble source;
    private Tet sourceCell;
    private int baseBubbles;
    private final Random rnd = new Random(0x1B2C3DL);
    /** What every entity looked like when it was put in: the oracle for "whole". */
    private final Map<String, EnhancedBubble.EntityRecord> expected = new HashMap<>();

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new ScriptedAccountant();
        metrics = new TopologyMetrics();
        executor = new TopologyExecutor(grid, accountant, metrics);
        baseBubbles = grid.getBubbleCount();

        var first = grid.getBubblesWithKeys().entrySet().iterator().next();
        source = first.getValue();
        sourceCell = Tet.tetrahedron(first.getKey());
    }

    @AfterEach
    void tearDown() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    // ---- split ----

    @Test
    void split_everyChildRecordEqualsTheParents() {
        populate(source, ENTITIES);

        var result = executor.execute(splitProposal(source));

        assertTrue(result.success(), result.message());
        assertNull(grid.getBubbleById(source.id()));
        assertEquals(baseBubbles + 7, grid.getBubbleCount());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        long childrenWithEntities = grid.getAllBubbles().stream().filter(b -> b.entityCount() > 0).count();
        assertTrue(childrenWithEntities >= 4, "the entities spread over the children: " + childrenWithEntities);
    }

    @Test
    void split_failingOnAMove_putsEveryRecordBackWhole() {
        populate(source, ENTITIES);
        accountant.refuseMove(ENTITIES / 2);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success());
        assertSame(source, grid.getBubbleById(source.id()), "the source stays in the grid");
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left behind");
        assertEquals(ENTITIES, source.entityCount());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    /** The splitter's own conservation check fails after the source is gone: the executor's late rollback. */
    @Test
    void split_failingTheSplittersValidation_lateRollbackPutsEveryRecordBackWhole() {
        populate(source, ENTITIES);
        accountant.failValidation(1);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must fail: " + result.message());
        assertEquals(1, accountant.validationFailures(), "the injected validation failure ran");
        assertSame(source, grid.getBubbleById(source.id()), "the grid undo puts the source back");
        assertEquals(baseBubbles, grid.getBubbleCount(), "the children are gone");
        assertEquals(ENTITIES, source.entityCount(), "the records are back in the source, not in the discarded children");
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    /** The executor's own validation fails after the splitter reported success. */
    @Test
    void split_failingTheExecutorsValidation_lateRollbackPutsEveryRecordBackWhole() {
        populate(source, ENTITIES);
        accountant.failValidation(2);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must fail: " + result.message());
        assertEquals(1, accountant.validationFailures(), "the injected validation failure ran");
        assertSame(source, grid.getBubbleById(source.id()));
        assertEquals(baseBubbles, grid.getBubbleCount());
        assertEquals(ENTITIES, source.entityCount());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    // ---- collapse ----

    @Test
    void collapse_theParentHoldsEveryChildsRecordWhole() {
        splitSource();

        var result = executor.execute(collapseProposal());

        assertTrue(result.success(), result.message());
        assertEquals(baseBubbles, grid.getBubbleCount());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    @Test
    void collapse_failingOnAMove_putsEveryRecordBackInItsChild() {
        splitSource();
        var before = holdings();
        accountant.refuseMove(ENTITIES / 2);

        var result = executor.execute(collapseProposal());

        assertFalse(result.success());
        assertEquals(baseBubbles + 7, grid.getBubbleCount(), "the children stay");
        assertEquals(before, holdings(), "every child holds the entities it held");
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    @Test
    void collapse_failingTheCollapsesValidation_putsEveryRecordBackInItsChild() {
        splitSource();
        var before = holdings();
        accountant.failValidation(1);

        var result = executor.execute(collapseProposal());

        assertFalse(result.success(), "the collapse must fail: " + result.message());
        assertEquals(1, accountant.validationFailures(), "the injected validation failure ran");
        assertEquals(baseBubbles + 7, grid.getBubbleCount(), "the children stay");
        assertEquals(before, holdings());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    /** The executor's own validation fails after the merger reported success: the late rollback. */
    @Test
    void collapse_failingTheExecutorsValidation_lateRollbackPutsEveryRecordBackInItsChild() {
        splitSource();
        var before = holdings();
        accountant.failValidation(2);

        var result = executor.execute(collapseProposal());

        assertFalse(result.success(), "the collapse must fail: " + result.message());
        assertEquals(1, accountant.validationFailures(), "the injected validation failure ran");
        assertEquals(baseBubbles + 7, grid.getBubbleCount(), "the grid undo puts the children back and drops the parent");
        assertEquals(before, holdings(), "the records went back to the children they came from");
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    // ---- merge (the entity-move mechanism, package-private since the AC-4 fence) ----

    @Test
    void merge_bubble1HoldsEveryRecordWhole() {
        var other = secondBubble();
        populate(source, ENTITIES / 2);
        populate(other, ENTITIES / 2);
        var merger = new BubbleMerger(grid, accountant, OperationTracker.NOOP, metrics);

        var result = merger.executeMerge(mergeProposal(source, other));

        assertTrue(result.success(), result.message());
        assertNull(grid.getBubbleById(other.id()));
        assertEquals(ENTITIES, source.entityCount());
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
    }

    @Test
    void merge_failingOnAMove_putsEveryRecordBackInBubble2() {
        var other = secondBubble();
        populate(source, ENTITIES / 2);
        populate(other, ENTITIES / 2);
        var merger = new BubbleMerger(grid, accountant, OperationTracker.NOOP, metrics);
        accountant.refuseMove(ENTITIES / 4);

        var result = merger.executeMerge(mergeProposal(source, other));

        assertFalse(result.success());
        assertSame(other, grid.getBubbleById(other.id()));
        assertEquals(ENTITIES / 2, source.entityCount(), "bubble1 holds only its own");
        assertEquals(ENTITIES / 2, other.entityCount(), "bubble2 holds every record it held");
        assertHeldWhole(grid.getAllBubbles(), ENTITIES);
        assertAccountantAgrees();
    }

    // ---- the late rollback survives a record that cannot move (executor's moveRecordBack) ----

    /**
     * One record's put into the re-added source throws during the executor's late rollback. That record goes back
     * into the child it came from and is then declared LOST (Luciferase-fy4fu): logged in full, its accountant entry
     * removed, the child removed from the grid. Every other record is restored to the source and the rollback
     * finishes, so the grid is the restored source with no child of it.
     */
    @Test
    void split_lateRollback_whenOnePutThrows_declaresThatRecordLostAndFinishesTheRollback() {
        populate(source, ENTITIES);
        var baseIds = RollbackAsserts.bubbleIds(grid);
        // Swap the source for a spy that shares its store, so a put into it can be made to throw.
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        var victim = expected.keySet().iterator().next();
        doThrow(new RuntimeException("put refused")).doCallRealMethod().when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim)));
        var atFailure = new ArrayList<EnhancedBubble>();
        var recordAtFailure = new java.util.concurrent.atomic.AtomicReference<String>();
        accountant.onValidationFailure(() -> {
            atFailure.addAll(grid.getAllBubbles());
            for (var bubble : atFailure) {
                if (bubble != spySource) {
                    bubble.getAllEntityRecords().stream().filter(r -> r.id().equals(victim))
                          .forEach(r -> recordAtFailure.set(r.toString()));
                }
            }
        });
        accountant.failValidation(1);

        try (var log = new RollbackAsserts.ExecutorLog()) {
        var result = executor.execute(splitProposal(spySource));

        assertFalse(result.success(), "the split must fail: " + result.message());
        assertEquals(1, accountant.validationFailures());
        assertEquals(List.of(UUID.fromString(victim)), result.lostEntities());
        assertEquals(baseBubbles, grid.getBubbleCount(), "the children are gone from the grid");
        assertEquals(ENTITIES - 1, spySource.entityCount(), "every record but one is back in the source");
        for (var r : spySource.getAllEntityRecords()) {
            assertNotEquals(victim, r.id());
            assertSameFields(expected.get(r.id()), r);
        }
        // The victim is in exactly one discarded child, whole.
        var holders = atFailure.stream().filter(b -> b != spySource && b.getEntities().contains(victim)).toList();
        assertEquals(1, holders.size(), "the refused record is not lost");
        assertSameFields(expected.get(victim), holders.get(0).getAllEntityRecords().stream()
                                                          .filter(r -> r.id().equals(victim)).findFirst().orElseThrow());
        assertEquals(1, atFailure.stream().filter(b -> b != spySource).mapToInt(EnhancedBubble::entityCount).sum(),
                     "nothing else is left in the discarded children");
        var holder = holders.get(0);
        assertNull(grid.getBubbleById(holder.id()), "the holder is out of the grid");
        assertNull(accountant.getLocationOfEntity(UUID.fromString(victim)), "the accountant entry is removed");
        assertEquals(Set.of(source.id()), accountant.getDistribution().keySet(),
                     "no child is accounted: the one that held the refused record is purged");
        RollbackAsserts.assertPartition(grid, accountant, baseIds);
        assertTrue(log.declaredLost(victim, recordAtFailure.get()), "the whole record is logged at error");
        }
    }

    @Test
    void moveRecordBack_withoutABubbleObject_movesNothing() {
        populate(source, 3);
        var other = secondBubble();
        var id = UUID.fromString(expected.keySet().iterator().next());

        assertFalse(executor.moveRecordBack(id, source.id(), null, other.id(), other));
        assertFalse(executor.moveRecordBack(id, source.id(), source, other.id(), null));

        assertEquals(3, source.entityCount());
        assertEquals(0, other.entityCount());
    }

    @Test
    void moveRecordBack_fromABubbleToItself_isAlreadyThere() {
        populate(source, 3);
        var id = UUID.fromString(expected.keySet().iterator().next());

        assertTrue(executor.moveRecordBack(id, source.id(), source, source.id(), source));

        assertEquals(3, source.entityCount());
        assertHeldWhole(List.of(source), 3);
    }

    @Test
    void moveRecordBack_whenTheSourceHoldsNoRecord_movesNothing() {
        populate(source, 3);
        var other = secondBubble();

        assertFalse(executor.moveRecordBack(UUID.randomUUID(), other.id(), other, source.id(), source));

        assertEquals(3, source.entityCount());
        assertEquals(0, other.entityCount());
    }

    @Test
    void moveRecordBack_whenThePutThrows_putsTheRecordBackWhereItWas() {
        populate(source, 3);
        var other = secondBubble();
        var refusing = spy(other);
        var id = expected.keySet().iterator().next();
        doThrow(new RuntimeException("put refused")).when(refusing).putRecord(argThat(r -> r != null));

        assertFalse(executor.moveRecordBack(UUID.fromString(id), source.id(), source, other.id(), refusing));

        assertEquals(3, source.entityCount(), "the record is back in the bubble it was taken from");
        assertEquals(0, other.entityCount());
        assertHeldWhole(List.of(source), 3);
    }

    @Test
    void moveRecord_whenNeitherBubbleTakesTheRecord_reportsItLost() {
        populate(source, 3);
        var other = secondBubble();
        var refusing = spy(other);
        var refusingSource = spy(source);
        var id = expected.keySet().iterator().next();
        doThrow(new RuntimeException("put refused")).when(refusing).putRecord(argThat(r -> r != null));
        doThrow(new RuntimeException("put back refused")).when(refusingSource).putRecord(argThat(r -> r != null));

        assertEquals(TopologyExecutor.RecordMove.LOST,
                     executor.moveRecord(UUID.fromString(id), source.id(), refusingSource, other.id(), refusing));

        assertEquals(2, source.entityCount(), "the record is in neither bubble");
        assertEquals(0, other.entityCount());
    }

    // ---- helpers ----

    private EnhancedBubble secondBubble() {
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            if (entry.getValue() != source) {
                return entry.getValue();
            }
        }
        throw new IllegalStateException("a one-cube grid has six leaves");
    }

    /** Puts {@code count} entities with distinct velocity, type and radius into {@code bubble}, inside its leaf. */
    private void populate(EnhancedBubble bubble, int count) {
        var cell = Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
        for (int i = 0; i < count; i++) {
            var uuid = new UUID(rnd.nextLong(), rnd.nextLong());
            var type = i % 2 == 0 ? EntityType.PREY : EntityType.PREDATOR;
            var record = new EnhancedBubble.EntityRecord(uuid.toString(), interiorPoint(cell), type, 3L,
                                                         new Vector3f(rnd.nextFloat() * 18f - 9f, rnd.nextFloat() * 18f - 9f,
                                                                      rnd.nextFloat() * 18f - 9f),
                                                         type, type == EntityType.PREY ? 42f : 45f);
            bubble.putRecord(record);
            accountant.register(bubble.id(), uuid);
            expected.put(record.id(), record);
        }
    }

    /** A seeded point strictly inside the tetrahedron. */
    private Point3f interiorPoint(Tet cell) {
        var v = cell.coordinates();
        var w = new double[4];
        double sum = 0;
        for (int k = 0; k < 4; k++) {
            w[k] = 0.05 + rnd.nextDouble();
            sum += w[k];
        }
        double x = 0, y = 0, z = 0;
        for (int k = 0; k < 4; k++) {
            x += w[k] / sum * v[k].x;
            y += w[k] / sum * v[k].y;
            z += w[k] / sum * v[k].z;
        }
        return new Point3f((float) x, (float) y, (float) z);
    }

    private SplitProposal splitProposal(EnhancedBubble bubble) {
        return new SplitProposal(UUID.randomUUID(), bubble.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    private MergeProposal mergeProposal(EnhancedBubble b1, EnhancedBubble b2) {
        return new MergeProposal(UUID.randomUUID(), b1.id(), b2.id(), DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    /** Collapses the 8 children that splitting {@link #source} made. */
    private CollapseProposal collapseProposal() {
        var anchor = grid.getAllBubbles().stream()
                         .filter(b -> Tet.tetrahedron(grid.getKeyForBubble(b.id())).l() > sourceCell.l())
                         .findFirst().orElseThrow();
        return new CollapseProposal(UUID.randomUUID(), anchor.id(), DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    private void splitSource() {
        populate(source, ENTITIES);
        var result = executor.execute(splitProposal(source));
        assertTrue(result.success(), result.message());
        assertEquals(baseBubbles + 7, grid.getBubbleCount());
    }

    /** Bubble id to the entity ids it holds. */
    private Map<UUID, Set<String>> holdings() {
        var map = new HashMap<UUID, Set<String>>();
        for (var bubble : grid.getAllBubbles()) {
            map.put(bubble.id(), new TreeSet<>(bubble.getEntities()));
        }
        return map;
    }

    /** Every put-in entity is held by exactly one of {@code bubbles}, with the record it was put in with. */
    private void assertHeldWhole(java.util.Collection<EnhancedBubble> bubbles, int count) {
        var seen = new HashMap<String, EnhancedBubble.EntityRecord>();
        for (var bubble : bubbles) {
            for (var r : bubble.getAllEntityRecords()) {
                assertNull(seen.put(r.id(), r), "entity " + r.id() + " is held twice");
            }
        }
        assertEquals(count, seen.size());
        assertEquals(expected.keySet(), seen.keySet());
        for (var entry : expected.entrySet()) {
            assertSameFields(entry.getValue(), seen.get(entry.getKey()));
        }
    }

    private static void assertSameFields(EnhancedBubble.EntityRecord want, EnhancedBubble.EntityRecord got) {
        assertEquals(want.position(), got.position(), "position of " + want.id());
        assertEquals(want.velocity(), got.velocity(), "velocity of " + want.id());
        assertEquals(want.type(), got.type(), "type of " + want.id());
        assertEquals(want.content(), got.content(), "content of " + want.id());
        assertEquals(want.sensingRadius(), got.sensingRadius(), "sensing radius of " + want.id());
    }

    /** Each bubble's store and the accountant hold the same ids. */
    private void assertAccountantAgrees() {
        List<EnhancedBubble> bubbles = new ArrayList<>(grid.getAllBubbles());
        for (var bubble : bubbles) {
            var held = new TreeSet<String>(bubble.getEntities());
            var accounted = new TreeSet<String>();
            accountant.entitiesInBubble(bubble.id()).forEach(u -> accounted.add(u.toString()));
            assertEquals(accounted, held, "accountant and store disagree for " + bubble.id());
        }
        assertTrue(accountant.validate().success());
    }

    /** An accountant that refuses its n-th move, or fails its n-th validation, once. */
    private static final class ScriptedAccountant extends EntityAccountant {
        private int refuseMoveNumber = -1;
        private int moves;
        private int failValidationNumber = -1;
        private int validations;
        private int validationFailures;
        private Runnable onValidationFailure = () -> { };

        /** Runs {@code action} at the moment a validation is made to fail. */
        void onValidationFailure(Runnable action) {
            onValidationFailure = action;
        }

        /** The n-th move from now (1 is the next) is refused. */
        void refuseMove(int n) {
            refuseMoveNumber = n;
            moves = 0;
        }

        /** The n-th validation from now (1 is the next) fails. */
        void failValidation(int n) {
            failValidationNumber = n;
            validations = 0;
        }

        int validationFailures() {
            return validationFailures;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            if (refuseMoveNumber > 0 && ++moves == refuseMoveNumber) {
                return false;
            }
            return super.moveBetweenBubbles(entityId, fromBubble, toBubble);
        }

        @Override
        public EntityValidationResult validate() {
            if (failValidationNumber > 0 && ++validations == failValidationNumber) {
                validationFailures++;
                onValidationFailure.run();
                return new EntityValidationResult(false, 1, List.of("injected validation failure"));
            }
            return super.validate();
        }
    }
}
