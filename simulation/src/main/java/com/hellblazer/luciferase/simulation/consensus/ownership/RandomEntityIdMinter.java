/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.NoArgGenerator;
import com.fasterxml.uuid.UUIDClock;
import com.hellblazer.luciferase.common.time.Clock;

import java.security.SecureRandom;
import java.util.Objects;
import java.util.Random;

/**
 * Identifiers that are random UUIDs of version 7 (RFC 9562), made by java-uuid-generator ({@code com.fasterxml.uuid}):
 * 48 bits of Unix time in milliseconds, then 74 bits that start at random. This class is the one place that chooses the
 * version and the library.
 * <p>
 * The generator is the library's {@code timeBasedEpochGenerator}. It draws from the random source when the clock reads
 * another millisecond than at the identifier before, and until it reads another one again it adds one to the 74 bits
 * for each identifier. A draw leaves the top one of the 74 bits clear, so it gives 73 random bits and leaves room for
 * at least 2^73 additions; past the 74 bits the generator throws {@link IllegalStateException}.
 * <p>
 * A new generator holds the time -1 and 74 zero bits, so it counts from zero, with no draw, if its first reading is -1:
 * two nodes on such a clock would give the same identifiers. Version 7's time field is unsigned and 48 bits wide, and
 * {@link #mint} throws for a clock that reads outside it. No other first reading is taken without a draw.
 * <p>
 * That no identifier comes twice therefore rests on this:
 * <ul>
 * <li>one generator within one millisecond: each identifier is one more than the one before;</li>
 * <li>two nodes in one millisecond: each drew its own start among 2^73, and they repeat only if the two runs overlap.
 * For runs of {@code m} and {@code n} identifiers the chance is below {@code (m + n) / 2^73};</li>
 * <li>a restarted node: a new generator, which draws anew; nothing is read back;</li>
 * <li>a clock that goes back within a process: the generator does not keep the latest time it has seen. It takes the
 * earlier time and draws anew, and does so again when the clock returns to a millisecond that it has used, so those
 * runs differ by their draws, as two nodes' do.</li>
 * </ul>
 * Identifiers sort by time, as strings too, as far as the clocks agree. Those that one generator makes while its clock
 * reads one millisecond sort in the order they were made, and each tells what the next will be. An identifier also
 * shows when it was minted. It is therefore not a secret: no caller may rely on one being unguessable.
 * <p>
 * The generator is safe for concurrent use; {@link CreatedEntities}, which has one of its own, does not need it to be.
 * <p>
 * A plain counter under the node's member digest is not used, because the maps keep no highest identifier: an entity
 * that never moved is in no map, and of a removed one nothing is left once its tombstone is dropped. The maps do keep
 * each node's closed runs, which could qualify a counter.
 */
final class RandomEntityIdMinter implements EntityIdMinter {

    private final NoArgGenerator generator;

    RandomEntityIdMinter(Clock clock) {
        this(clock, new SecureRandom());
    }

    /** @param random a {@link SecureRandom}, or a seeded source in a test */
    RandomEntityIdMinter(Clock clock, Random random) {
        Objects.requireNonNull(clock, "clock cannot be null");
        Objects.requireNonNull(random, "random");
        this.generator = Generators.timeBasedEpochGenerator(random, new UUIDClock() {
            @Override
            public long currentTimeMillis() {
                var now = clock.currentTimeMillis();
                if (now < 0 || now >= 1L << 48) {
                    throw new IllegalStateException("not a version 7 time: " + now + " ms, read from " + clock);
                }
                return now;
            }
        });
    }

    @Override
    public String mint() {
        return generator.generate().toString();
    }
}
