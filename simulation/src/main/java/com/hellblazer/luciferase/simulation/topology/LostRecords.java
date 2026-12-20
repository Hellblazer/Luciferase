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
