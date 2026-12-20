package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * The owner's rule for a record that a rollback cannot put back (Luciferase-fy4fu, decided 2026-12-20): the record is
 * logged in full at error, its accountant entry is removed, and the entity is listed as lost. A splitter or merger
 * that meets such a record inside its own undo uses this, and reports the ids to the executor with a
 * {@link RecordsLostException} (added to the exception it rethrows as a suppressed one) or in its result.
 */
final class LostRecords {

    private LostRecords() {
    }

    /**
     * Declares the record lost: logs it in full at error, removes the accountant entry wherever it is, and returns the
     * entity id, or {@code null} if the record id is not a UUID (the accountant holds nothing for it).
     *
     * @param site   the log prefix, such as {@code "[SPLIT-ab12cd34] Rollback:"}
     * @param reason what could not be done
     */
    static UUID declare(Logger log, EntityAccountant accountant, String site, EnhancedBubble.EntityRecord record,
                        String reason, Throwable cause) {
        log.error("{} the record of entity {} is declared LOST: {}; record={}", site, record.id(), reason, record, cause);
        try {
            var id = UUID.fromString(record.id());
            var location = accountant.getLocationOfEntity(id);
            if (location != null) {
                accountant.unregister(location, id);
            }
            return id;
        } catch (IllegalArgumentException notAUuid) {
            log.error("{} the lost record's id {} is not a UUID, so the accountant holds nothing for it", site,
                      record.id());
            return null;
        }
    }

    /** Every id named by a {@link RecordsLostException} in the throwable, its suppressed exceptions and its causes. */
    static List<UUID> idsIn(Throwable thrown) {
        var ids = new LinkedHashSet<UUID>();
        collect(thrown, ids, new ArrayList<>());
        return List.copyOf(ids);
    }

    /** Every id named by a {@link RecordsLostException} in the failures. */
    static List<UUID> idsIn(List<? extends Throwable> failures) {
        var ids = new LinkedHashSet<UUID>();
        for (var failure : failures) {
            collect(failure, ids, new ArrayList<>());
        }
        return List.copyOf(ids);
    }

    /** True if a {@link TilingChangedException} is in the throwable, its suppressed exceptions or its causes. */
    static boolean tilingChangedIn(Throwable thrown) {
        return findTilingChanged(thrown, new ArrayList<>());
    }

    private static boolean findTilingChanged(Throwable thrown, List<Throwable> seen) {
        if (thrown == null || seen.stream().anyMatch(t -> t == thrown)) {
            return false;
        }
        seen.add(thrown);
        if (thrown instanceof TilingChangedException) {
            return true;
        }
        for (var suppressed : thrown.getSuppressed()) {
            if (findTilingChanged(suppressed, seen)) {
                return true;
            }
        }
        return findTilingChanged(thrown.getCause(), seen);
    }

    /**
     * Adds {@code other} to {@code target} as a suppressed exception unless it is {@code target} itself:
     * {@link Throwable#addSuppressed} throws for that, and a failure list can hold one instance twice (a reused or
     * cached exception), which would abort the undo before the lost ids were reported.
     */
    static void suppress(Throwable target, Throwable other) {
        if (other != null && other != target) {
            target.addSuppressed(other);
        }
    }

    /**
     * Adds every failure to {@code target} as a suppressed exception, the ones that carry lost ids first, and never
     * {@code target} itself (see {@link #suppress}).
     */
    static void suppressAll(Throwable target, List<? extends Throwable> failures) {
        for (var failure : failures) {
            if (failure instanceof RecordsLostException) {
                suppress(target, failure);
            }
        }
        for (var failure : failures) {
            if (!(failure instanceof RecordsLostException)) {
                suppress(target, failure);
            }
        }
    }

    /**
     * Throws the first failure with the others suppressed. The markers (lost ids, changed tiling) are suppressed
     * first, so no later failure can keep them from being added. Returns if there is no failure.
     */
    static void throwFirst(List<RuntimeException> failures, List<UUID> lost, boolean tilingChanged, String tilingMessage) {
        var all = new ArrayList<RuntimeException>();
        if (!lost.isEmpty()) {
            all.add(new RecordsLostException(lost));
        }
        if (tilingChanged) {
            all.add(new TilingChangedException(tilingMessage));
        }
        if (failures.isEmpty() && all.isEmpty()) {
            return;
        }
        RuntimeException first;
        if (failures.isEmpty()) {
            first = all.remove(0);
        } else {
            first = failures.get(0);
        }
        for (var marker : all) {
            suppress(first, marker);
        }
        for (var failure : failures) {
            suppress(first, failure);
        }
        throw first;
    }

    private static void collect(Throwable thrown, LinkedHashSet<UUID> ids, List<Throwable> seen) {
        if (thrown == null || seen.stream().anyMatch(t -> t == thrown)) {
            return;
        }
        seen.add(thrown);
        if (thrown instanceof RecordsLostException lost) {
            ids.addAll(lost.lost());
        }
        for (var suppressed : thrown.getSuppressed()) {
            collect(suppressed, ids, seen);
        }
        collect(thrown.getCause(), ids, seen);
    }
}
