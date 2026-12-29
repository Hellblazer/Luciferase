/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Which nodes has this member not heard of in the log for so long that their lease is over? (RDR-025, "Taking over a
 * dead node's entities": <em>The members' side</em>.)
 * <p>
 * It notes, on this member's clock, when it first saw each node's present beat in the maps. That is later than the
 * node's submission of the batch, from which the node counts its {@link Lease}. A checkpoint needs no special case: a
 * beat that it brings is noted when it is seen.
 * <p>
 * A log that stood still would make everybody look silent. So a node is reported only after {@value #OWN_BATCHES}
 * batches of this member, each first submitted after the node's last beat was seen, have been applied.
 * <p>
 * It belongs to the thread that decides.
 */
public final class SilenceWatch {

    /** So many batches of its own show a member that the log goes on. */
    public static final int OWN_BATCHES = 3;

    private static final class Heard {
        final long run;
        final long beats;
        final long nanos;
        /** This member's submissions up to here were made before the beat was seen. */
        final long after;
        int own;

        Heard(long run, long beats, long nanos, long after) {
            this.run = run;
            this.beats = beats;
            this.nanos = nanos;
            this.after = after;
        }
    }

    private final Digest             self;
    private final LeaseTimes         times;
    private final Clock              clock;
    private final Map<Digest, Heard> heard     = new TreeMap<>(OwnershipMap.NODE_ORDER);
    /** This member's batches that are not applied yet, numbered in the order of their first submission. */
    private final Map<BatchId, Long> submitted = new LinkedHashMap<>();
    private       long               submissions;

    public SilenceWatch(Digest self, LeaseTimes times, Clock clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** To be called with what {@link SubmitRule.Decision#submit} holds; a repeated submission changes nothing. */
    public void submitting(Collection<Batch> batches) {
        for (var batch : batches) {
            if (!submitted.containsKey(batch.id())) {
                submitted.put(batch.id(), ++submissions);
            }
        }
    }

    /**
     * Takes up what the maps hold and says who is silent. To be called on every tick, so that a beat is noted soon.
     *
     * @return the entries for this member's next batch, in node order: none against itself, against a node that is
     * evicted, or against one that this member's entry stands against already
     */
    public List<Silent> silent(OwnershipMaps maps) {
        var ownership = maps.ownership();
        var now = clock.nanoTime();
        ownership.nodes().forEach((node, state) -> {
            var last = heard.get(node);
            if (last == null || last.run != state.run() || last.beats != state.beats()) {
                heard.put(node, new Heard(state.run(), state.beats(), now, submissions));
            }
        });
        for (var entries = submitted.entrySet().iterator(); entries.hasNext(); ) {
            var entry = entries.next();
            if (ownership.isClosed(self, entry.getKey().run())) {
                entries.remove();
            } else if (ownership.isApplied(entry.getKey())) {
                heard.values().stream().filter(h -> entry.getValue() > h.after).forEach(h -> h.own++);
                entries.remove();
            }
        }
        var silent = new ArrayList<Silent>();
        ownership.nodes().forEach((node, state) -> {
            var last = heard.get(node);
            if (!node.equals(self) && state.evictedBy() == null && !self.equals(state.silentBy())
                && now - last.nanos >= times.silence().toNanos() && last.own >= OWN_BATCHES) {
                silent.add(new Silent(node, last.run, last.beats));
            }
        });
        return silent;
    }
}
