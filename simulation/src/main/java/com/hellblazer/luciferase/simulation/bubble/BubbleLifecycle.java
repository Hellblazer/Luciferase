package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.bubble.*;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Handles bubble merge (join) based on interaction affinity.
 * <p>
 * Join Algorithm:
 * 1. Detect overlapping bounds
 * 2. Calculate interaction affinity
 * 3. If affinity > 0.6, trigger join
 * 4. Determine smaller/larger by entity count
 * 5. Transfer entities from smaller to larger
 * 6. Recalculate tetrahedral bounds
 * 7. Update VON neighbors
 * 8. Emit BubbleEvent.Merge
 * 9. Shutdown dissolved bubble
 *
 * @author hal.hildebrand
 */
public class BubbleLifecycle {
    private static final float MERGE_THRESHOLD = 0.6f;  // 60% cross-bubble interactions

    private final Consumer<BubbleEvent> eventEmitter;
    private volatile Clock clock = Clock.system();
    private volatile Supplier<UUID> uuidSupplier = UUID::randomUUID;
    // Logical simulation-time bucket source for Merge events. Every other bubble
    // event uses a logical tick count as the bucket; wall-clock milliseconds
    // (the previous behavior) mixed incompatible timestamp semantics and made
    // cross-event causality comparison impossible (Luciferase-0frcy.82). Default
    // 0L until a sim-time source is injected via setBucketSupplier().
    private volatile LongSupplier bucketSupplier = () -> 0L;

    public BubbleLifecycle(Consumer<BubbleEvent> eventEmitter) {
        this.eventEmitter = eventEmitter;
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Inject a UUID supplier for deterministic merged-bubble IDs in tests.
     *
     * @param uuidSupplier supplier of merged-bubble IDs
     */
    public void setUuidSupplier(Supplier<UUID> uuidSupplier) {
        this.uuidSupplier = uuidSupplier;
    }

    /**
     * Inject a logical simulation-time source used to stamp Merge events.
     * The supplied value must be the same logical tick count used by all other
     * bubble events (e.g. {@code executionEngine.getCurrentBucket()}), never
     * wall-clock milliseconds.
     *
     * @param bucketSupplier logical simulation-time (tick count) supplier
     */
    public void setBucketSupplier(LongSupplier bucketSupplier) {
        this.bucketSupplier = bucketSupplier;
    }

    /**
     * Determine if two bubbles should join based on affinity.
     */
    public boolean shouldJoin(EnhancedBubble b1, EnhancedBubble b2, float affinity) {
        return affinity > MERGE_THRESHOLD;
    }

    /**
     * Calculate interaction affinity between two bubbles.
     */
    public float calculateAffinity(EnhancedBubble b1, EnhancedBubble b2, int crossBubbleInteractions, int totalInteractions) {
        if (totalInteractions == 0) {
            return 0.5f; // Boundary value for zero interactions
        }
        return (float) crossBubbleInteractions / totalInteractions;
    }

    /**
     * Perform join operation, merging two bubbles. The Merge event is stamped
     * with the logical simulation-time bucket from the injected bucket supplier.
     */
    public EnhancedBubble performJoin(EnhancedBubble b1, EnhancedBubble b2) {
        return performJoin(b1, b2, bucketSupplier.getAsLong());
    }

    /**
     * Perform join operation, merging two bubbles, stamping the Merge event with
     * the supplied logical simulation-time {@code bucket} (a tick count — never
     * wall-clock milliseconds; see Luciferase-0frcy.82).
     */
    public EnhancedBubble performJoin(EnhancedBubble b1, EnhancedBubble b2, long bucket) {
        int size1 = b1.entityCount();
        int size2 = b2.entityCount();

        // Calculate merged bounds BEFORE transferring (while both have bounds)
        BubbleBounds mergedBounds = calculateMergedBounds(b1.bounds(), b2.bounds());

        // Create a new merged bubble with a (possibly injected) ID.
        // Use the finer (min) spatial level and the larger frame budget of the
        // source bubbles so the merge never coarsens spatial resolution and the
        // result has enough frame time to cover the combined entity load.
        byte mergedLevel = (byte) Math.min(b1.getSpatialLevel(), b2.getSpatialLevel());
        long mergedFrameMs = Math.max(b1.getTargetFrameMs(), b2.getTargetFrameMs());
        var merged = newMergedBubble(uuidSupplier.get(), mergedLevel, mergedFrameMs);

        // Transfer all entities from both bubbles to the new merged bubble. If the second transfer is refused
        // (an id both bubbles hold), the first one is undone, so both bubbles hold what they held and the
        // merged bubble is empty; the refusal is rethrown (Luciferase-onv6v).
        transferEntities(b1, merged);
        try {
            transferEntities(b2, merged);
        } catch (RuntimeException refused) {
            // The refusal is what the caller gets. If the undo fails as well, that failure rides along as
            // suppressed, and the merged bubble is closed either way.
            try {
                transferEntities(merged, b1);
            } catch (RuntimeException undoFailure) {
                refused.addSuppressed(undoFailure);
            } finally {
                merged.close();
            }
            throw refused;
        }

        // Merge VON neighbors: merged gets union of both neighbor sets
        for (UUID neighbor : b1.getVonNeighbors()) {
            merged.addVonNeighbor(neighbor);
        }
        for (UUID neighbor : b2.getVonNeighbors()) {
            merged.addVonNeighbor(neighbor);
        }

        // Emit merge event stamped with the logical simulation-time bucket
        // (tick count), consistent with all other bubble events.
        eventEmitter.accept(new BubbleEvent.Merge(
            b1.id(), b2.id(), merged.id(),
            bucket, size1, size2
        ));

        return merged;
    }

    /** The bubble a join merges into; a seam so a test can observe it. */
    EnhancedBubble newMergedBubble(UUID id, byte level, long targetFrameMs) {
        return new EnhancedBubble(id, level, targetFrameMs);
    }

    /**
     * Calculate merged bounds encompassing both bubbles.
     */
    public BubbleBounds calculateMergedBounds(BubbleBounds bounds1, BubbleBounds bounds2) {
        // A bubble that holds no entity has no bounds (Luciferase-59ui2): the merge of one bubble's box and nothing is
        // that box, and of two empty bubbles is nothing.
        if (bounds1 == null) {
            return bounds2;
        }
        if (bounds2 == null) {
            return bounds1;
        }
        return BubbleBounds.encompassing(bounds1, bounds2);
    }

    /**
     * Update VON neighbors after merge.
     */
    public void updateVonNeighbors(EnhancedBubble merged, EnhancedBubble dissolved1, EnhancedBubble dissolved2, List<EnhancedBubble> affectedNeighbors) {
        // For each affected neighbor, update their VON neighbor references
        for (EnhancedBubble neighbor : affectedNeighbors) {
            // Remove references to both dissolved bubbles
            // (One will be the merged bubble, but remove+add ensures correct state)
            neighbor.removeVonNeighbor(dissolved1.id());
            neighbor.removeVonNeighbor(dissolved2.id());

            // Add reference to merged bubble
            neighbor.addVonNeighbor(merged.id());
        }
    }

    /**
     * Transfer entities from source to target bubble.
     */
    public void transferEntities(EnhancedBubble source, EnhancedBubble target) {
        // Idempotent: if source is already empty, nothing to do
        if (source.entityCount() == 0) {
            return;
        }

        // Hold both bubbles' mutation locks (UUID order, deadlock-free) for the whole move so the
        // snapshot, the target adds, and the source removes are atomic w.r.t. concurrent
        // migration/merge/split writers (Luciferase-n7io1). The snapshot is taken under the lock so it
        // cannot be stale relative to a racing writer.
        try (var ignored = MutationLocks.lock(source, target)) {
            var entities = source.getAllEntityRecords();

            // Transfer each entity to target as a whole record (velocity, type and sensing radius included).
            // The target refuses an id it already holds. Then the ids this call has put are taken out again, so
            // the target holds what it held before (including its own copy of the refused id) and the source,
            // which is not touched until every put has succeeded, still holds everything. The refusal is
            // rethrown (Luciferase-onv6v).
            var put = new ArrayList<String>(entities.size());
            try {
                for (var entity : entities) {
                    target.putRecord(entity);
                    put.add(entity.id());
                }
            } catch (RuntimeException refused) {
                for (var id : put) {
                    target.takeRecord(id);
                }
                throw refused;
            }

            // Take all entities from source
            for (var entity : entities) {
                source.takeRecord(entity.id());
            }
        }
    }
}
