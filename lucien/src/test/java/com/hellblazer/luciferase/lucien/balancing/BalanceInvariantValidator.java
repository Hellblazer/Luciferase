/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;

/**
 * Validates the 2:1 balance invariant across partitions.
 *
 * <p>The 2:1 balance invariant requires that the height difference between
 * any two adjacent nodes in the tree is at most 1.
 *
 * <p>Validates, from the trees themselves and without the ghost layer or the balance checker:
 * <ul>
 *   <li>Every entity a partition's cells hold is held by one of them, and that cell contains its position</li>
 *   <li>No entity is held by two partitions</li>
 *   <li>Occupied cells of different partitions that touch differ by at most one level</li>
 * </ul>
 * <p>It does not check 2:1 between two cells of one partition: the cross-partition balance does not make it so.
 *
 * @author hal.hildebrand
 */
public class BalanceInvariantValidator {

    private static final Logger log = LoggerFactory.getLogger(BalanceInvariantValidator.class);

    private final int partitionCount;
    private final List<ValidationViolation> violations = Collections.synchronizedList(new ArrayList<>());

    public BalanceInvariantValidator(int partitionCount) {
        this.partitionCount = partitionCount;
        log.info("Created balance invariant validator for {} partitions", partitionCount);
    }

    /**
     * Validate the 2:1 balance invariant for a registry's partitions.
     *
     * @param registry the partition registry to validate
     * @return validation result with details
     */
    public ValidationResult validate(InMemoryPartitionRegistry registry) {
        violations.clear();

        var byRank = new TreeMap<Integer, List<Cell>>();
        var everywhere = new HashSet<LongEntityID>();
        for (var partition : registry.getAllPartitions()) {
            byRank.put(partition.rank(), validatePartitionInvariant(partition, everywhere));
        }

        validateCrossPartitionConsistency(byRank);

        var valid = violations.isEmpty();
        var details = String.format("Validated %d partitions: %s",
                                   partitionCount,
                                   valid ? "All valid" : violations.size() + " violations");

        log.info("{}", details);
        return new ValidationResult(valid, details, violations);
    }

    /**
     * Every entity of a partition is in one cell, which contains its position. Returns the partition's occupied cells.
     */
    private List<Cell> validatePartitionInvariant(InMemoryPartitionRegistry.Partition partition,
                                                  Set<LongEntityID> everywhere) {
        var cells = new ArrayList<Cell>();
        for (var tree : partition.forest().getAllTrees()) {
            var index = tree.getSpatialIndex();
            index.nodes().forEach(node -> {
                if (node.entityIds().isEmpty()) {
                    return;
                }
                var key = node.sfcIndex();
                var origin = MortonCurve.decode(key.getMortonCode());
                var width = Constants.lengthAtLevel(key.getLevel());
                var cell = new Cell(key, origin, width);
                cells.add(cell);
                for (var id : node.entityIds()) {
                    var position = index.getEntityPosition(id);
                    if (!cell.contains(position)) {
                        violate(partition.rank(), "entity outside its cell", id + " at " + position + " in " + key);
                    }
                    if (!everywhere.add(id)) {
                        violate(partition.rank(), "entity held twice", id + " again in " + key);
                    }
                }
            });
        }
        return cells;
    }

    /** Touching cells of different partitions differ by at most one level. */
    private void validateCrossPartitionConsistency(Map<Integer, List<Cell>> byRank) {
        for (var lower : byRank.entrySet()) {
            for (var higher : byRank.entrySet()) {
                if (higher.getKey() <= lower.getKey()) {
                    continue;
                }
                for (var a : lower.getValue()) {
                    for (var b : higher.getValue()) {
                        if (Math.abs(a.key().getLevel() - b.key().getLevel()) > 1 && a.touches(b)) {
                            violate(lower.getKey(), "2:1", a.key() + " touches " + b.key() + " of partition "
                                                           + higher.getKey());
                        }
                    }
                }
            }
        }

        log.debug("Validated cross-partition consistency for {} partitions", partitionCount);
    }

    private void violate(int rank, String type, String details) {
        violations.add(new ValidationViolation(rank, type, details));
    }

    /** An occupied cell: a cube of side {@code width} at {@code origin}. */
    private record Cell(MortonKey key, int[] origin, int width) {
        private boolean contains(Point3f point) {
            var at = new float[] { point.x, point.y, point.z };
            for (var axis = 0; axis < 3; axis++) {
                if (at[axis] < origin[axis] || at[axis] >= origin[axis] + width) {
                    return false;
                }
            }
            return true;
        }

        /** Whether the two closed cubes meet, at a face, an edge or a corner. */
        private boolean touches(Cell other) {
            for (var axis = 0; axis < 3; axis++) {
                if (origin[axis] > other.origin[axis] + other.width || other.origin[axis] > origin[axis] + width) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Record of a single validation violation.
     */
    public record ValidationViolation(
        int partitionRank,
        String violationType,
        String details
    ) {
    }

    /**
     * Validation result combining all checks.
     */
    public record ValidationResult(
        boolean valid,
        String details,
        List<ValidationViolation> violations
    ) {
        /**
         * Get violation summary.
         */
        public String getSummary() {
            if (violations.isEmpty()) {
                return "No violations";
            }
            return String.format("%d violations: %s",
                               violations.size(),
                               violations.stream()
                                   .map(v -> v.violationType() + " (partition " + v.partitionRank() + ")")
                                   .distinct()
                                   .toList());
        }
    }
}
