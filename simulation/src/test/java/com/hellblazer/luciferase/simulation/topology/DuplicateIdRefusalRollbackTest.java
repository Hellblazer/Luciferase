package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.topology.events.SplitEvent;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Luciferase-onv6v: {@code putRecord} refuses an id the bubble already holds. Ownership is exclusive, so a
 * duplicate needs an earlier bug; these tests plant one (an id held by two bubbles, set up directly through
 * the stores) and check that the refusal no longer leaves a split, collapse or merge half done.
 * <p>
 * Each test takes a snapshot before the operation (the record every bubble holds for every id, and what the
 * accountant holds for every bubble) and compares it with the state afterwards: the same ids in the same
 * number of bubbles, every record whole (velocity, type, sensing radius), the accountant agreeing with the
 * stores, and the operation reported as failed.
 * <p>
 * Where the duplicate is planted in the middle of the operation (an unlocked writer adding an id that was already
 * moved), most tests plant a copy equal to the record it copies, so the snapshot taken before the operation
 * still describes the end state. The tests whose names say "differingCopies" plant a degraded copy (zero
 * velocity, zero sensing radius, as {@code addEntity} makes it) and pin the rule: the copy in the bubble the
 * accountant names survives, the other is dropped, and nothing else changes.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class DuplicateIdRefusalRollbackTest {

    private static final int ENTITIES = 48;

    private TetreeBubbleGrid grid;
    private HookAccountant accountant;
    private TopologyMetrics metrics;
    private TopologyExecutor executor;
    private EnhancedBubble source;
    private Tet sourceCell;
    private int baseBubbles;
    private final Random rnd = new Random(0x0DD1DL);

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new HookAccountant();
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

    // ---- collapse ----

    /**
     * Two children hold one id. The collapse reaches the second holder after the earlier children's entities
     * have moved into the parent; the parent refuses the id. Everything goes back, and the collapse fails.
     */
    @Test
    void collapse_whenTwoChildrenHoldOneId_failsAndPutsEveryRecordBack() {
        splitSource();
        var order = childrenInCollapseOrder();
        var nonEmpty = order.stream().filter(b -> b.entityCount() > 0).toList();
        var holder = nonEmpty.get(0);
        var latePlace = nonEmpty.get(nonEmpty.size() - 1);
        assertNotSame(holder, latePlace);
        var duplicated = holder.getAllEntityRecords().get(0);
        latePlace.putRecord(duplicated);   // the planted duplicate: only the store knows it
        var before = snapshot();
        assertTrue(before.holders(duplicated.id()) == 2);

        var result = executor.execute(collapseProposal());

        assertFalse(result.success(), "the collapse must report failure: " + result.message());
        assertEquals(baseBubbles + 7, grid.getBubbleCount(), "the children stay in the grid");
        assertEquals(before, snapshot());
        assertAccountantAgrees(before);
    }

    // ---- merge (the entity-move mechanism, package-private since the AC-4 fence) ----

    @Test
    void merge_whenBubble1AlreadyHoldsAnIdOfBubble2_failsAndPutsEveryRecordBack() {
        var other = secondBubble();
        populate(source, ENTITIES / 2);
        populate(other, ENTITIES / 2);
        var records = other.getAllEntityRecords();
        var duplicated = records.get(records.size() - 1);   // reached last, after the others moved
        source.putRecord(duplicated);                       // planted: the accountant keeps it under bubble2
        var before = snapshot();
        var merger = new BubbleMerger(grid, accountant, OperationTracker.NOOP, metrics);

        var result = merger.executeMerge(new MergeProposal(UUID.randomUUID(), source.id(), other.id(),
                                                           DigestAlgorithm.DEFAULT.getOrigin(), 1_000L));

        assertFalse(result.success(), "the merge must report failure: " + result.message());
        assertSame(other, grid.getBubbleById(other.id()), "bubble2 stays in the grid");
        assertEquals(before, snapshot());
        assertAccountantAgrees(before);
    }

    // ---- split ----

    /**
     * An unlocked writer re-adds an id that the split already moved into a child. The next drain pass moves it
     * to the same child, which refuses it. The split rolls back and fails; the id's copy in the child, which
     * the rollback finds already in the source, is dropped, so the id is held once, as before.
     */
    @Test
    void split_whenAMovedIdIsReAddedToTheSource_failsAndPutsEveryRecordBack() {
        populate(source, ENTITIES);
        var before = snapshot();
        reAddFirstMovedRecordToTheSourceAtMove(3, -1);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must report failure: " + result.message());
        assertSame(source, grid.getBubbleById(source.id()), "the source stays in the grid");
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left behind");
        assertEquals(before, snapshot());
        assertAccountantAgrees(before);
    }

    /**
     * The same id is back in the source when a later move is refused. The split's rollback puts the id's moved
     * record back into the source, which refuses it; the rollback must not abort there. It goes on with every
     * other record, and the id stays held once.
     */
    @Test
    void split_rollbackThatMeetsADuplicateInTheSource_stillRestoresEveryOtherRecord() {
        populate(source, ENTITIES);
        var before = snapshot();
        reAddFirstMovedRecordToTheSourceAtMove(ENTITIES / 2, ENTITIES / 2);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must report failure: " + result.message());
        assertSame(source, grid.getBubbleById(source.id()));
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left behind");
        assertEquals(before, snapshot());
        assertAccountantAgrees(before);
    }

    // ---- the executor's late rollback ----

    /**
     * The splitter's validation fails after the source has left the grid, and an unlocked writer has put one of
     * the moved ids back into the source. The late rollback cannot put the child's record there. The source
     * keeps the copy it holds; every other record is restored; the result says which entity was not restored
     * cleanly.
     */
    @Test
    void split_lateRollback_whenTheSourceAlreadyHoldsAnId_keepsItsCopyAndReportsTheEntity() {
        populate(source, ENTITIES);
        var before = snapshot();
        var victim = new AtomicReference<String>();
        accountant.onValidationFailure(() -> {
            for (var bubble : grid.getAllBubbles()) {
                var records = bubble.getAllEntityRecords();
                if (!records.isEmpty() && bubble != source) {
                    victim.set(records.get(0).id());
                    source.putRecord(records.get(0));   // an unlocked writer re-adds it to the removed source
                    return;
                }
            }
            fail("no child holds a record");
        });
        accountant.failValidation(1);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must report failure: " + result.message());
        assertEquals(1, accountant.validationFailures());
        assertNotNull(victim.get());
        assertSame(source, grid.getBubbleById(source.id()), "the grid undo puts the source back");
        assertEquals(baseBubbles, grid.getBubbleCount());
        assertEquals(before, snapshot());
        assertAccountantAgrees(before);
        assertEquals(List.of(UUID.fromString(victim.get())), result.unrestoredEntities(),
                     "the result names the entity whose record could not be moved back");
        assertTrue(result.message().contains(victim.get()), "the message names it too: " + result.message());
    }

    /**
     * A record that the destination refuses for another reason goes back into the child it came from, and the
     * rollback then DECLARES IT LOST (Luciferase-fy4fu): the record is logged in full at error, the accountant entry
     * is removed, the child is removed from the grid, and the result lists the entity as unrestored and as lost. The
     * grid ends as the restored source with no child of it. The forced refusal is a spy source whose put of one
     * record throws.
     */
    @Test
    void split_lateRollback_whenAPutThrows_theRecordIsDeclaredLostAndTheGridIsAPartition() {
        populate(source, ENTITIES);
        var baseIds = RollbackAsserts.bubbleIds(grid);
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        var all = new ArrayList<>(spySource.getAllEntityRecords());
        var victim = all.get(0).id();
        doThrow(new RuntimeException("put refused")).doCallRealMethod().when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim)));
        accountant.failValidation(1);
        var children = new AtomicReference<List<UUID>>();
        executor.addListener(event -> {
            if (event instanceof SplitEvent split) {
                children.set(split.childBubbleIds());
            }
        });
        var atFailure = new ArrayList<EnhancedBubble>();
        var recordAtFailure = new AtomicReference<String>();
        accountant.onValidationFailure(() -> {
            atFailure.addAll(grid.getAllBubbles());
            for (var bubble : atFailure) {
                if (bubble != spySource) {
                    bubble.getAllEntityRecords().stream().filter(r -> r.id().equals(victim))
                          .forEach(r -> recordAtFailure.set(r.toString()));
                }
            }
        });

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(splitProposal(spySource));

            assertFalse(result.success(), "the split must fail: " + result.message());
            assertEquals(List.of(UUID.fromString(victim)), result.unrestoredEntities());
            assertEquals(List.of(UUID.fromString(victim)), result.lostEntities(), "it is declared lost");
            assertTrue(result.message().contains(victim), "the message names the entity: " + result.message());
            assertEquals(ENTITIES - 1, spySource.entityCount(), "every other record is back in the source");

            // The record was in exactly one child; that child is out of the grid now, and so is the record.
            var holders = atFailure.stream().filter(b -> b != spySource && b.getEntities().contains(victim)).toList();
            assertEquals(1, holders.size(), "the refused record was held once");
            var holder = holders.get(0);
            assertNull(grid.getBubbleById(holder.id()), "the holder is out of the grid");
            assertEquals(baseBubbles, grid.getBubbleCount());
            assertTrue(children.get().contains(holder.id()), "and it was one of the split's children");
            assertNull(accountant.getLocationOfEntity(UUID.fromString(victim)), "the accountant entry is removed");
            assertFalse(accountant.getDistribution().containsKey(holder.id()), "no id points at the removed bubble");
            assertEquals(ENTITIES - 1, accountant.entitiesInBubble(spySource.id()).size());
            assertEquals(ENTITIES - 1, accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum());
            RollbackAsserts.assertPartition(grid, accountant, baseIds);
            assertNotNull(recordAtFailure.get(), "the test saw the record in its child");
            assertTrue(log.declaredLost(victim, recordAtFailure.get()), "the whole record is logged at error");
        }
    }


    /**
     * Neither bubble takes the record: the source refuses it and the child it came from refuses it back. The record
     * is lost. The result lists the entity as lost, the accountant entry is removed with it (no bubble holds the
     * record, so the accountant names nothing for it), and the error log carries the whole record (a mutant that
     * stops reporting LOST fails the list assertion).
     */
    @Test
    void split_lateRollback_whenNeitherBubbleTakesTheRecord_listsItAsLostAndLogsTheRecord() {
        var spyChildren = new boolean[1];
        grid = new TetreeBubbleGrid((byte) 21) {
            @Override
            public void addBubble(EnhancedBubble bubble, com.hellblazer.luciferase.lucien.tetree.TetreeKey<?> key) {
                super.addBubble(spyChildren[0] && !org.mockito.Mockito.mockingDetails(bubble).isSpy() ? spy(bubble) : bubble, key);
            }
        };
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new HookAccountant();
        executor = new TopologyExecutor(grid, accountant, metrics);
        baseBubbles = grid.getBubbleCount();
        var first = grid.getBubblesWithKeys().entrySet().iterator().next();
        source = first.getValue();
        sourceCell = Tet.tetrahedron(first.getKey());

        populate(source, ENTITIES);
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        var victimRecord = new ArrayList<>(spySource.getAllEntityRecords()).get(0);
        var victim = victimRecord.id();
        doThrow(new RuntimeException("source refuses")).when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim)));
        spyChildren[0] = true;
        accountant.failValidation(1);
        accountant.onValidationFailure(() -> {
            for (var bubble : grid.getAllBubbles()) {
                if (bubble != spySource && org.mockito.Mockito.mockingDetails(bubble).isSpy()) {   // the split's children
                    doThrow(new RuntimeException("child refuses")).when(bubble)
                        .putRecord(argThat(r -> r != null && r.id().equals(victim)));
                }
            }
        });
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(TopologyExecutor.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var result = executor.execute(splitProposal(spySource));

            assertFalse(result.success(), result.message());
            assertEquals(List.of(UUID.fromString(victim)), result.unrestoredEntities());
            assertTrue(grid.getAllBubbles().stream().noneMatch(b -> b.getEntities().contains(victim)),
                       "no bubble holds the lost record");
            assertEquals(List.of(UUID.fromString(victim)), result.lostEntities());
            assertNull(accountant.getLocationOfEntity(UUID.fromString(victim)),
                       "the accountant entry goes with the record that no bubble holds");
            assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                                                            && e.getFormattedMessage().contains("LOST")
                                                            && e.getFormattedMessage().contains(victimRecord.toString())),
                       "the whole record is logged at error");
            assertTrue(accountant.validate().success());
        } finally {
            logger.detachAppender(appender);
        }
    }

    // ---- differing copies: the copy in the bubble the accountant names survives ----

    /** Split rollback: the source holds a degraded copy of a moved id; that copy survives, the child's whole record is dropped. */
    @Test
    void split_rollbackThatMeetsADuplicate_withDifferingCopies_keepsTheSourcesCopyAndChangesNothingElse() {
        populate(source, ENTITIES);
        var before = snapshot();
        var planted = reAddFirstMovedRecordToTheSourceAtMove(ENTITIES / 2, ENTITIES / 2, true);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must report failure: " + result.message());
        assertSame(source, grid.getBubbleById(source.id()));
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left behind");
        var id = planted.get().id();
        assertNotEquals(before.stores().get(source.id()).get(id), planted.get(), "the copies differ");
        assertEquals(0f, planted.get().sensingRadius());
        assertSurvivor(before, id, source.id(), planted.get());
        assertAccountantAgrees(before);
    }

    /**
     * Collapse rollback: while the rollback moves an entity back, a writer re-adds its id to the child it came
     * from, as a degraded copy. The child refuses the parent's record; the catch keeps the child's copy, drops the
     * parent's, and the rollback finishes with every other record.
     */
    @Test
    void collapse_rollbackThatMeetsADuplicateInAChild_withDifferingCopies_keepsTheChildsCopyAndFinishes() {
        splitSource();
        var before = snapshot();
        var planted = new AtomicReference<EnhancedBubble.EntityRecord>();
        var holderId = new AtomicReference<UUID>();
        accountant.onMove((number, entityId) -> {
            if (number == 31) {   // the first move of the rollback: moves 1..29 went through, 30 was refused
                var id = entityId.toString();
                for (var entry : before.stores().entrySet()) {
                    if (entry.getValue().containsKey(id)) {
                        var original = entry.getValue().get(id);
                        planted.set(new EnhancedBubble.EntityRecord(id, original.position(), original.content(), 99L));
                        holderId.set(entry.getKey());
                    }
                }
                grid.getBubbleById(holderId.get()).putRecord(planted.get());
            }
        });
        accountant.refuseMove(30);

        var result = executor.execute(collapseProposal());

        assertFalse(result.success(), "the collapse must report failure: " + result.message());
        assertNotNull(planted.get(), "the rollback ran its first move");
        assertEquals(baseBubbles + 7, grid.getBubbleCount(), "the children stay in the grid");
        assertSurvivor(before, planted.get().id(), holderId.get(), planted.get());
        assertAccountantAgrees(before);
    }

    /**
     * Executor late rollback with a live source bubble: a record sits in a bubble that stays in the grid, the
     * accountant names that bubble, and the bubble the rollback restores it to already holds a degraded copy of
     * the id. The id is then absent from the live bubble and held once, by the destination, with its own copy.
     * (Putting the record back where it came from, as for any other refusal, would leave it in both.)
     */
    @Test
    void lateRollback_whenTheLiveSourceBubbleHoldsTheRecord_dropsItAndTheDestinationKeepsItsCopy() {
        var other = secondBubble();
        populate(source, ENTITIES);
        var before = snapshot();
        var victim = new AtomicReference<String>();
        var planted = new AtomicReference<EnhancedBubble.EntityRecord>();
        accountant.onValidationFailure(() -> {
            for (var bubble : grid.getAllBubbles()) {
                var records = bubble.getAllEntityRecords();
                if (bubble != source && bubble != other && !records.isEmpty()) {
                    var record = records.get(0);
                    victim.set(record.id());
                    bubble.takeRecord(record.id());
                    other.putRecord(record);   // the record now sits in a bubble that stays in the grid ...
                    assertTrue(accountant.moveBetweenBubbles(UUID.fromString(record.id()), bubble.id(), other.id()));
                    planted.set(new EnhancedBubble.EntityRecord(record.id(), record.position(), record.content(), 99L));
                    source.putRecord(planted.get());   // ... and the restore destination holds a degraded copy
                    return;
                }
            }
            fail("no child holds a record");
        });
        accountant.failValidation(1);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "the split must report failure: " + result.message());
        assertSame(other, grid.getBubbleById(other.id()), "the source bubble of the record stays in the grid");
        assertFalse(other.getEntities().contains(victim.get()), "the id is absent from the live bubble it was taken from");
        assertSurvivor(before, victim.get(), source.id(), planted.get());
        assertEquals(1, snapshot().holders(victim.get()), "and held once, by the destination");
        assertEquals(List.of(UUID.fromString(victim.get())), result.unrestoredEntities());
        assertAccountantAgrees(before);
    }

    // ---- helpers ----

    /**
     * An unlocked writer adds, to the source, a copy of the record the split moved first, just before move
     * number {@code addAt}; if {@code refuseAt} is positive, that move is refused. The original is taken from the
     * source at move 1, before the split takes it out. The copy is equal to it, or, when {@code degraded}, made
     * the way {@code addEntity} makes a record (zero velocity, zero sensing radius). Returns the planted copy once
     * it exists.
     */
    private AtomicReference<EnhancedBubble.EntityRecord> reAddFirstMovedRecordToTheSourceAtMove(int addAt, int refuseAt,
                                                                                               boolean degraded) {
        var first = new AtomicReference<EnhancedBubble.EntityRecord>();
        var planted = new AtomicReference<EnhancedBubble.EntityRecord>();
        accountant.onMove((number, entityId) -> {
            if (number == 1) {
                first.set(source.getAllEntityRecords().stream().filter(r -> r.id().equals(entityId.toString()))
                                .findFirst().orElseThrow());
            }
            if (number == addAt) {
                var original = first.get();
                planted.set(degraded ? new EnhancedBubble.EntityRecord(original.id(), original.position(),
                                                                        original.content(), 99L)
                                     : original);
                source.putRecord(planted.get());
            }
        });
        if (refuseAt > 0) {
            accountant.refuseMove(refuseAt);
        }
        return planted;
    }

    private void reAddFirstMovedRecordToTheSourceAtMove(int addAt, int refuseAt) {
        reAddFirstMovedRecordToTheSourceAtMove(addAt, refuseAt, false);
    }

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

    /** The eight children of the split, in the order the collapse visits them. */
    private List<EnhancedBubble> childrenInCollapseOrder() {
        var anchorKey = grid.getAllBubbles().stream().map(b -> grid.getKeyForBubble(b.id()))
                            .filter(k -> Tet.tetrahedron(k).l() > sourceCell.l()).findFirst().orElseThrow();
        var siblings = Tet.tetrahedron(anchorKey).parent().geometricSubdivide();
        var children = new ArrayList<EnhancedBubble>();
        for (var sibling : siblings) {
            children.add(grid.getBubble(sibling.tmIndex()));
        }
        return children;
    }

    /** What every bubble holds (the whole record for every id) and what the accountant holds for every bubble. */
    private record Snapshot(Map<UUID, Map<String, EnhancedBubble.EntityRecord>> stores, Map<UUID, Set<UUID>> accounted) {
        int holders(String id) {
            return (int) stores.values().stream().filter(m -> m.containsKey(id)).count();
        }
    }

    private Snapshot snapshot() {
        var stores = new HashMap<UUID, Map<String, EnhancedBubble.EntityRecord>>();
        for (var bubble : grid.getAllBubbles()) {
            var records = new HashMap<String, EnhancedBubble.EntityRecord>();
            for (var r : bubble.getAllEntityRecords()) {
                records.put(r.id(), r);
            }
            stores.put(bubble.id(), records);
        }
        var accounted = new HashMap<UUID, Set<UUID>>();
        for (var bubbleId : accountant.getDistribution().keySet()) {
            accounted.put(bubbleId, new TreeSet<>(accountant.entitiesInBubble(bubbleId)));
        }
        return new Snapshot(stores, accounted);
    }

    /**
     * The state afterwards is the state before, except that bubble {@code bubbleId} holds {@code survivor} for
     * {@code id}: the copy in the bubble the accountant names survived, and nothing else changed.
     */
    private void assertSurvivor(Snapshot before, String id, UUID bubbleId, EnhancedBubble.EntityRecord survivor) {
        var expected = new HashMap<UUID, Map<String, EnhancedBubble.EntityRecord>>();
        before.stores().forEach((k, v) -> expected.put(k, new HashMap<>(v)));
        expected.get(bubbleId).put(id, survivor);
        assertEquals(expected, snapshot().stores(), "only the dropped copy's id changed hands: the survivor is the named bubble's copy");
    }

    /**
     * The accountant holds, for every bubble, the ids the bubble held before the operation, except that it never
     * knew the planted duplicate: its set for a bubble is the snapshot's, and it validates.
     */
    private void assertAccountantAgrees(Snapshot before) {
        assertEquals(before.accounted(), snapshot().accounted(), "the accountant holds what it held before");
        assertTrue(accountant.validate().success());
    }

    /** An accountant that can run a hook before each move, refuse its n-th move, or fail its n-th validation, once. */
    private static final class HookAccountant extends EntityAccountant {
        private int refuseMoveNumber = -1;
        private int moves;
        private int failValidationNumber = -1;
        private int validations;
        private int validationFailures;
        private Runnable onValidationFailure = () -> { };
        private java.util.function.BiConsumer<Integer, UUID> onMove = (n, id) -> { };

        void onMove(java.util.function.BiConsumer<Integer, UUID> hook) {
            onMove = hook;
            moves = 0;
        }

        void onValidationFailure(Runnable action) {
            onValidationFailure = action;
        }

        void refuseMove(int n) {
            refuseMoveNumber = n;
            moves = 0;
        }

        void failValidation(int n) {
            failValidationNumber = n;
            validations = 0;
        }

        int validationFailures() {
            return validationFailures;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            moves++;
            onMove.accept(moves, entityId);
            if (refuseMoveNumber > 0 && moves == refuseMoveNumber) {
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
