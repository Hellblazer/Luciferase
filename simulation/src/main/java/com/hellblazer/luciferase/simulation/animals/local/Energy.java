// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.simulation.behavior.Ecology;

/**
 * Hunter balance and consumption per millisecond, both in fixed subunits. Settle through the
 * current instant with {@link #at(long)} before changing rate, crediting meals or reserving a child.
 */
public record Energy(long balance, long rate, long asOf) {
    /** Subunits per Ecology unit. The factor of three makes both default rates exact. */
    public static final long SCALE = 3_000_000L;

    private static final long BIRTH_SALT = 0x6A09E667F3BCC909L;

    public Energy {
        if (balance < 0 || rate < 0 || asOf < 0) {
            throw new IllegalArgumentException("Negative balance, rate or simulation time");
        }
    }

    public static Energy hunter(int wholeUnits, Ecology rules, long now, boolean resting) {
        return new Energy(Math.min(wholeUnits, rules.maxEnergy()) * SCALE, drain(rules, resting), now);
    }

    public Energy at(long now) {
        if (now < asOf) {
            throw new IllegalArgumentException("Cannot settle energy backwards");
        }
        long elapsed = now - asOf;
        // Bound the debit before multiplication, even if the caller advances well beyond exhaustion.
        long left = rate > 0 && elapsed > balance / rate ? 0 : balance - elapsed * rate;
        return new Energy(left, rate, now);
    }

    public Energy rate(Ecology rules, boolean resting) {
        return new Energy(balance, drain(rules, resting), asOf);
    }

    public Energy meal(Ecology rules) {
        long cap = rules.maxEnergy() * SCALE;
        long credit = rules.mealEnergy() * SCALE;
        return new Energy(balance >= cap - credit ? cap : balance + credit, rate, asOf);
    }

    /** First empty instant, or Long.MAX_VALUE if there is no representable future deadline. */
    public long exhaustion() {
        if (balance == 0) {
            return asOf;
        }
        if (rate == 0) {
            return Long.MAX_VALUE;
        }
        long delay = Math.ceilDiv(balance, rate);
        return delay > Long.MAX_VALUE - asOf ? Long.MAX_VALUE : asOf + delay;
    }

    public long share() {
        return balance / 2;
    }

    public Energy afterBirth() {
        if (share() == 0) {
            throw new IllegalStateException("Child needs a positive share");
        }
        return new Energy(balance - share(), rate, asOf);
    }

    public boolean eligible(Ecology rules, int others) {
        return share() > 0 && balance >= rules.birthEnergy() * SCALE && others <= rules.birthCompany();
    }

    /** Use the birth opportunity ordinal even if the animal has made extra steering decisions. */
    public static boolean preyBirth(long seed, long id, long ordinal, Ecology rules, int nearby) {
        if (nearby >= rules.preyBirthCrowd()) {
            return false;
        }
        long bits = mix(mix(mix(seed ^ BIRTH_SALT) + id) + ordinal);
        double draw = (bits >>> 11) * 0x1p-53;
        return draw < rules.preyBirthChance() * (1.0f - (float) nearby / rules.preyBirthCrowd());
    }

    private static long drain(Ecology rules, boolean resting) {
        double fraction = resting ? rules.torporDrain() : 1.0;
        double perMs = Ecology.FULL_ENERGY * SCALE * fraction / (1000.0 * rules.drainSeconds());
        // A finite positive drain must eventually exhaust the hunter, even below one subunit per ms.
        return perMs > 0 ? Math.max(1L, Math.round(perMs)) : 0;
    }

    /** SplitMix64 finalizer, using all 64 bits of the animal ID. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
