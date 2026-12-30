/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * May this node still run entities, or could the others have given it up? (RDR-025, "Taking over a dead node's
 * entities": <em>The node's side</em>.)
 * <p>
 * The lease lasts from the moment the node <em>first submitted</em> a batch of its current run, and counts only once the
 * node's maps hold that batch as applied. The moment it was applied would be too late: another member can have applied
 * the batch long before this node does, and counts from then.
 * <p>
 * It also ends when the monotonic clock and the wall clock have come apart since that submission. The monotonic clock
 * of a machine that was suspended can have stood still.
 * <p>
 * It belongs to the thread that decides, like the {@link Outbox}, and is asked at the start of the tick and again before
 * anything is sent. A node that has lost it keeps its entities in memory and runs them again when a later batch renews
 * it, if the maps still give them to the node ({@link RunRule}).
 */
public final class Lease {

    private record Moment(long nanos, long millis) {
    }

    private final Digest               self;
    private final LeaseTimes           times;
    private final Clock                clock;
    /** The first submission of each batch that the maps do not hold as applied yet. */
    private final Map<BatchId, Moment> submitted = new HashMap<>();
    private       Moment               lastSubmitted;
    private       Moment               renewed;

    public Lease(Digest self, LeaseTimes times, Clock clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * To be called with what {@link SubmitRule.Decision#submit} holds, before it is handed to the log. A batch that is
     * submitted again keeps its first moment.
     */
    public void submitting(Collection<Batch> batches) {
        var now = now();
        for (var batch : batches) {
            if (submitted.putIfAbsent(batch.id(), now) == null) {
                lastSubmitted = now;
            }
        }
    }

    /** Whether it is time for a batch even if there is nothing to say. */
    public boolean beatDue() {
        return lastSubmitted == null || clock.nanoTime() - lastSubmitted.nanos() >= times.beat().toNanos();
    }

    /** Whether the node holds its lease now, by what {@code maps} hold as applied. */
    public boolean held(OwnershipMaps maps) {
        renew(maps.ownership());
        if (renewed == null) {
            return false;
        }
        var now = now();
        var elapsed = now.nanos() - renewed.nanos();
        var apart = Math.abs((now.millis() - renewed.millis()) - elapsed / 1_000_000);
        return elapsed < times.lease().toNanos() && apart <= times.tolerance().toMillis();
    }

    private void renew(OwnershipMap ownership) {
        for (var entries = submitted.entrySet().iterator(); entries.hasNext(); ) {
            var entry = entries.next();
            var id = entry.getKey();
            if (ownership.isClosed(self, id.run())) {
                entries.remove();
            } else if (ownership.isApplied(id)) {
                if (renewed == null || entry.getValue().nanos() - renewed.nanos() > 0) {
                    renewed = entry.getValue();
                }
                entries.remove();
            }
        }
    }

    private Moment now() {
        return new Moment(clock.nanoTime(), clock.currentTimeMillis());
    }
}
