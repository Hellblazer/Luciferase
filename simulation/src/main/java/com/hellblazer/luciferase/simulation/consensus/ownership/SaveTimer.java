/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.Collection;
import java.util.Objects;

/**
 * Says when this node is to ask for the next save mark (RDR-025, "Saving a world"). The first node of the view asks when
 * the interval is over. If the log has no mark a while later, the second one asks too, and so on: two marks are more than
 * is needed and do no harm.
 * <p>
 * It belongs to the thread that decides, like the {@link Outbox}.
 */
public final class SaveTimer {

    private final Digest    self;
    private final SaveTimes times;
    private final Clock     clock;
    private       long      since;

    public SaveTimer(Digest self, SaveTimes times, Clock clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.since = clock.nanoTime();
    }

    /** The interval begins now: a save mark was applied, or there is nothing yet that could be saved. */
    public void begin() {
        since = clock.nanoTime();
    }

    /** @param view the members of the node's present view */
    public boolean due(Collection<Digest> view) {
        if (!view.contains(self)) {
            return false;
        }
        long before = view.stream().filter(m -> OwnershipMap.NODE_ORDER.compare(m, self) < 0).count();
        return clock.nanoTime() - since >= times.interval().plus(times.grace().multipliedBy(before)).toNanos();
    }
}
