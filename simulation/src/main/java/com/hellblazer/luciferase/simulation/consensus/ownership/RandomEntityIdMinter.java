/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.common.time.Clock;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

/**
 * Identifiers that are random UUIDs of version 7 (RFC 9562): 48 bits of Unix time in milliseconds, the version and
 * variant, and 74 random bits. This class is the one place that chooses the version. A restart takes nothing from the
 * node's earlier life, so nothing has to be read back.
 * <p>
 * That no identifier comes twice rests on the 74 random bits, not on the time: two nodes that mint in one millisecond,
 * or a node whose clock stands still or goes back, differ by those bits alone. The time only makes identifiers of
 * different milliseconds sort by it, as strings too, as far as the clocks agree. Within one millisecond the order is
 * random, and an identifier shows when it was minted.
 * <p>
 * A plain counter under the node's member digest is not used, because the maps keep no highest identifier: an entity
 * that never moved is in no map, and of a removed one nothing is left once its tombstone is dropped. The maps do keep
 * each node's closed runs, which could qualify a counter.
 */
final class RandomEntityIdMinter implements EntityIdMinter {

    private final Clock  clock;
    private final Random random;

    RandomEntityIdMinter(Clock clock) {
        this(clock, new SecureRandom());
    }

    /** @param random a {@link SecureRandom}, or a seeded source in a test */
    RandomEntityIdMinter(Clock clock, Random random) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.random = Objects.requireNonNull(random, "random");
    }

    @Override
    public String mint() {
        // The JDK has no factory for version 7 before release 26.
        long most = clock.currentTimeMillis() << 16 | 0x7000L | random.nextLong() & 0x0FFFL;
        long least = 0x8000_0000_0000_0000L | random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL;
        return new UUID(most, least).toString();
    }
}
