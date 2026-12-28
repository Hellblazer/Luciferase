package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;

/**
 * Validates a ghost layer after partition recovery (Phase 4.3).
 * <p>
 * Each check reads the layer as it is, with what the caller says it knows of the partitions:
 * <ul>
 *   <li><b>Duplicates</b>: an entity of one owner rank and tree that is held twice in one cell, at one position or two.
 *   A tree may hold an entity in several cells, nested ones included (an entity with bounds spans them), so ghosts of
 *   one entity in different cells are not duplicates. Ghosts of one entity ID from different ranks or trees are
 *   different ghosts: each tree gives its own IDs, so nothing says they are one entity.</li>
 *   <li><b>Stale copies</b>: ghosts of one entity in different cells at two positions. These are warnings
 *   ({@link ValidationResult#warnings}) and leave the layer valid.</li>
 *   <li><b>Orphans</b>: a ghost whose owner rank is not in the topology, or whose cell, or the nearest cell containing
 *   it that has a registered owner, is registered to another rank.</li>
 *   <li><b>Boundary gaps</b>: a cell that a neighbouring partition is known to hold entities in, with no ghost of that
 *   rank in it or below it.</li>
 * </ul>
 * <p>
 * <b>What it cannot know.</b> A ghost layer says what was received, not what there is. So a gap is found only for the
 * cells the caller names as held; with none named, none is looked for. A cell with no registered owner is held against
 * no rank. A ghost that is out of date but alone (its entity moved or removed) reads as any other. Positions of one
 * entity can differ where the layer took newer ghosts for some of its cells and not for others: one of the two is out
 * of date, which is warned of, and nothing in a ghost says which.
 * <p>
 * <b>Thread Safety</b>: This class is immutable and thread-safe. Multiple threads can safely validate concurrently.
 * A layer being changed while it is validated is judged as one snapshot of its ghosts.
 *
 * @see RecoveryPhase#VALIDATING
 */
public class GhostLayerValidator {

    /** The most findings of one kind that are spelled out; the counts are of all of them. */
    private static final int LISTED = 20;

    /**
     * Result of ghost layer validation.
     * <p>
     * Immutable record containing validation outcome and detailed counts
     * of detected inconsistencies.
     *
     * @param valid true if validation passed (no errors), false otherwise
     * @param duplicateCount number of duplicate entity instances detected
     * @param orphanCount number of orphaned ghost elements detected
     * @param boundaryGapCount number of missing boundary elements detected
     * @param errors list of human-readable error messages (empty if valid)
     * @param warnings ghosts at a position their entity is no longer at, which do not make the layer invalid
     */
    public record ValidationResult(
        boolean valid,
        int duplicateCount,
        int orphanCount,
        int boundaryGapCount,
        List<String> errors,
        List<String> warnings
    ) {
        /** A result with no warnings. */
        public ValidationResult(boolean valid, int duplicateCount, int orphanCount, int boundaryGapCount,
                                List<String> errors) {
            this(valid, duplicateCount, orphanCount, boundaryGapCount, errors, List.of());
        }

        /**
         * Compact constructor with validation.
         */
        public ValidationResult {
            if (duplicateCount < 0) {
                throw new IllegalArgumentException("duplicateCount must be non-negative");
            }
            if (orphanCount < 0) {
                throw new IllegalArgumentException("orphanCount must be non-negative");
            }
            if (boundaryGapCount < 0) {
                throw new IllegalArgumentException("boundaryGapCount must be non-negative");
            }
            if (errors == null) {
                throw new IllegalArgumentException("errors cannot be null");
            }
            if (warnings == null) {
                throw new IllegalArgumentException("warnings cannot be null");
            }
            // Make the lists immutable
            errors = List.copyOf(errors);
            warnings = List.copyOf(warnings);
        }

        /**
         * Create successful validation result (no errors).
         *
         * @return ValidationResult with valid=true and zero error counts
         */
        public static ValidationResult success() {
            return new ValidationResult(true, 0, 0, 0, List.of());
        }

        /**
         * Create validation result with errors.
         *
         * @param duplicates duplicate count
         * @param orphans orphan count
         * @param gaps boundary gap count
         * @param errorMessages list of error descriptions
         * @return ValidationResult with valid=false and error details
         */
        public static ValidationResult withErrors(
            int duplicates,
            int orphans,
            int gaps,
            List<String> errorMessages
        ) {
            return new ValidationResult(false, duplicates, orphans, gaps, errorMessages);
        }
    }

    /**
     * {@link #validate(GhostLayer, Set, int, Function, Map)} with no registered cell owners and no cells named as held:
     * duplicates, and ghosts of ranks that are not in the topology.
     */
    public <Key extends SpatialKey<Key>, ID extends EntityID, Content> ValidationResult validate(
    GhostLayer<Key, ID, Content> ghostLayer, Set<Integer> activeRanks, int failedRank) {
        return validate(ghostLayer, activeRanks, failedRank, key -> OptionalInt.empty(), Map.of());
    }

    /**
     * Validate ghost layer consistency.
     *
     * @param ghostLayer the ghost layer to validate; a null one fails
     * @param activeRanks the ranks registered in the topology, the recovering one among them
     * @param failedRank rank of the failed partition that was recovered, -1 where none is
     * @param ownerOf the rank a cell is registered to, empty where none is
     * @param heldByNeighbours cells beside this partition that neighbouring partitions are known to hold entities in,
     *                         each with the rank that holds it
     * @return validation result with counts and an error message for each finding, the first {@value #LISTED} of each
     *         kind spelled out
     * @throws IllegalArgumentException if activeRanks, ownerOf or heldByNeighbours is null, or failedRank is below -1
     */
    public <Key extends SpatialKey<Key>, ID extends EntityID, Content> ValidationResult validate(
    GhostLayer<Key, ID, Content> ghostLayer, Set<Integer> activeRanks, int failedRank,
    Function<? super Key, OptionalInt> ownerOf, Map<Key, Integer> heldByNeighbours) {
        if (activeRanks == null) {
            throw new IllegalArgumentException("activeRanks cannot be null");
        }
        if (failedRank < -1) {
            throw new IllegalArgumentException("failedRank must be >= -1, got: " + failedRank);
        }
        if (ownerOf == null || heldByNeighbours == null) {
            throw new IllegalArgumentException("ownerOf and heldByNeighbours cannot be null");
        }
        if (ghostLayer == null) {
            return ValidationResult.withErrors(0, 0, 0, List.of(
            "Ghost layer is null (expected valid ghost layer instance)"));
        }

        var ghosts = ghostLayer.getAllGhostElements();
        var stale = new ArrayList<String>();
        var duplicates = duplicates(ghosts, stale);
        var orphans = orphans(ghosts, activeRanks, failedRank, ownerOf);
        var gaps = gaps(ghosts, heldByNeighbours);

        var errors = new ArrayList<String>();
        list(errors, "duplicate", duplicates);
        list(errors, "orphan", orphans);
        list(errors, "boundary gap", gaps);
        var warnings = new ArrayList<String>();
        list(warnings, "stale copy", stale);
        return new ValidationResult(errors.isEmpty(), duplicates.size(), orphans.size(), gaps.size(), errors,
                                    warnings);
    }

    /**
     * {@link #validate(GhostLayer, Set, int)} with no failed partition (validating initial state, or after manual
     * intervention).
     */
    public <Key extends SpatialKey<Key>, ID extends EntityID, Content> ValidationResult validate(
    GhostLayer<Key, ID, Content> ghostLayer, Set<Integer> activeRanks) {
        return validate(ghostLayer, activeRanks, -1);
    }

    /**
     * The entities held twice in one cell. One held in several cells is one entity that spans them, nested ones
     * included, where its copies are at one position. A copy in another cell at another position was taken before the
     * entity moved or after: it is put in {@code stale}. That is a state a pushed layer can be in, since an answer that
     * is not complete retires only what it supersedes, and the next complete answer for the cell retires the copy that is
     * gone; nothing
     * in a ghost says which of the two that is.
     */
    private static <Key extends SpatialKey<Key>, ID extends EntityID, Content> List<String> duplicates(
    List<GhostElement<Key, ID, Content>> ghosts, List<String> stale) {
        var found = new ArrayList<String>();
        var first = new HashMap<List<Object>, GhostElement<Key, ID, Content>>(); // by rank, tree and entity
        var cells = new HashMap<List<Object>, Integer>();                        // by rank, tree, entity and cell
        for (var ghost : ghosts) {
            var held = List.<Object>of(ghost.getOwnerRank(), ghost.getGlobalTreeId(), ghost.getEntityId());
            var inCell = List.<Object>of(held, ghost.getSpatialKey());
            if (cells.merge(inCell, 1, Integer::sum) > 1) {
                found.add(describe(ghost) + " is held twice in that cell");
                continue;
            }
            var other = first.putIfAbsent(held, ghost);
            if (other != null && !other.getPosition().equals(ghost.getPosition())) {
                stale.add(describe(ghost) + " is at " + ghost.getPosition() + " there and at " + other.getPosition()
                          + " in " + other.getSpatialKey());
            }
        }
        return found;
    }

    private static <Key extends SpatialKey<Key>, ID extends EntityID, Content> List<String> orphans(
    List<GhostElement<Key, ID, Content>> ghosts, Set<Integer> activeRanks, int failedRank,
    Function<? super Key, OptionalInt> ownerOf) {
        var found = new ArrayList<String>();
        for (var ghost : ghosts) {
            var rank = ghost.getOwnerRank();
            if (!activeRanks.contains(rank)) {
                found.add(describe(ghost) + (rank == failedRank ? ": the failed partition's rank " : ": rank ") + rank
                          + " is not in the topology");
                continue;
            }
            for (var cell = ghost.getSpatialKey(); cell != null; cell = cell.parent()) {
                var owner = ownerOf.apply(cell);
                if (owner.isPresent()) {
                    if (owner.getAsInt() != rank) {
                        found.add(describe(ghost) + ": the cell " + cell + " belongs to rank " + owner.getAsInt());
                    }
                    break;
                }
            }
        }
        return found;
    }

    private static <Key extends SpatialKey<Key>, ID extends EntityID, Content> List<String> gaps(
    List<GhostElement<Key, ID, Content>> ghosts, Map<Key, Integer> heldByNeighbours) {
        var found = new ArrayList<String>();
        heldByNeighbours.forEach((cell, rank) -> {
            var covered = ghosts.stream()
                                .anyMatch(g -> g.getOwnerRank() == rank && within(g.getSpatialKey(), cell));
            if (!covered) {
                found.add("No ghost of rank " + rank + " in the cell " + cell + ", which it holds entities in");
            }
        });
        return found;
    }

    private static <Key extends SpatialKey<Key>> boolean within(Key key, Key cell) {
        for (var k = key; k != null; k = k.parent()) {
            if (Objects.equals(k, cell)) {
                return true;
            }
        }
        return false;
    }

    private static String describe(GhostElement<?, ?, ?> ghost) {
        return "Entity " + ghost.getEntityId() + " of rank " + ghost.getOwnerRank() + ", tree " + ghost.getGlobalTreeId()
               + ", in " + ghost.getSpatialKey();
    }

    private static void list(List<String> errors, String kind, List<String> found) {
        found.stream().limit(LISTED).forEach(finding -> errors.add("Ghost " + kind + ": " + finding));
        if (found.size() > LISTED) {
            errors.add("Ghost " + kind + ": and " + (found.size() - LISTED) + " more");
        }
    }
}
