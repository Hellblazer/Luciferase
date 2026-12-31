/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.joou.ULong;

import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * What CHOAM says of a member that a person may have to act on: that it is behind the others' stores, or has halted.
 * Each change is noted. A node in either state may never get to the step of its start that it waits for, so it looks
 * while it waits ({@link #watching}) as well as afterwards. Nothing is done about either here: that is the operator's.
 *
 * @author hal.hildebrand
 */
public final class MemberReports {

    private final Supplier<Optional<ULong>>  behind;
    private final Supplier<OptionalInt>      halted;
    private final BiConsumer<String, Object> note;
    private       Optional<ULong>            wasBehind = Optional.empty(); // guarded by this, as the next
    private       OptionalInt                wasHalted = OptionalInt.empty();

    /**
     * @param behind {@link NetworkNode#behindTheStores}
     * @param halted {@link NetworkNode#halted}
     * @param note   told "behindTheStores" or "halted", and the new value, which is null when it is over
     */
    public MemberReports(Supplier<Optional<ULong>> behind, Supplier<OptionalInt> halted,
                         BiConsumer<String, Object> note) {
        this.behind = behind;
        this.halted = halted;
        this.note = note;
    }

    /** Note what has changed since the last look. */
    public synchronized void look() {
        var nowBehind = behind.get();
        if (!nowBehind.equals(wasBehind)) {
            wasBehind = nowBehind;
            note.accept("behindTheStores", nowBehind.map(ULong::longValue).orElse(null));
        }
        var nowHalted = halted.get();
        if (!nowHalted.equals(wasHalted)) {
            wasHalted = nowHalted;
            note.accept("halted", nowHalted.isPresent() ? nowHalted.getAsInt() : null);
        }
    }

    /** @return the condition, which looks each time it is asked */
    public BooleanSupplier watching(BooleanSupplier condition) {
        return () -> {
            look();
            return condition.getAsBoolean();
        };
    }
}
