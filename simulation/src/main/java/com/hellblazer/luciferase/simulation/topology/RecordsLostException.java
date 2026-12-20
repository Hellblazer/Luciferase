package com.hellblazer.luciferase.simulation.topology;

import java.util.List;
import java.util.UUID;

/**
 * Carries the ids of the entities whose records an undo declared lost (Luciferase-fy4fu) from the splitter or merger
 * to the executor. It is never the exception a caller sees first: the splitter or merger adds it to the exception it
 * rethrows as a suppressed one, so the original type reaches the caller. The executor reads the ids with
 * {@link LostRecords#idsIn(Throwable)}.
 */
final class RecordsLostException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<UUID> lost;

    RecordsLostException(List<UUID> lost) {
        super("the records of " + lost.size() + " entit" + (lost.size() == 1 ? "y" : "ies") + " were declared lost: " + lost,
              null, false, false);
        this.lost = List.copyOf(lost);
    }

    List<UUID> lost() {
        return lost;
    }
}
