// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.simulation.behavior.Ecology;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EnergyTest {
    private static final Ecology RULES = new Ecology(1000, 0, 4, 5, 10, 6, 1, 1, 4);

    @Test
    void fractionSurvivesIntermediateChecksUntilFirstEmptyMillisecond() {
        var start = new Energy(10, 6, 17);
        assertEquals(19, start.exhaustion());
        assertEquals(4, start.at(18).balance());
        assertEquals(19, start.at(18).exhaustion());
        assertEquals(start.at(19), start.at(18).at(19));
        assertEquals(0, start.at(19).balance());
        assertThrows(IllegalArgumentException.class, () -> start.at(16));
    }

    @Test
    void defaultDrainIsExactAcrossRestAndResume() {
        var start = Energy.hunter(Ecology.FULL_ENERGY, Ecology.DEFAULT, 0, false);
        assertEquals(150_000, start.exhaustion());
        var rest = start.at(50_000).rate(Ecology.DEFAULT, true);
        assertEquals(250_000, rest.exhaustion());
        assertEquals(175_000, rest.at(100_000).rate(Ecology.DEFAULT, false).exhaustion());
    }

    @Test
    void zeroRatePreservesAnEmptyCheckAndAMealCanSaveIt() {
        var start = Energy.hunter(1, RULES, 8, false);
        var empty = start.at(9).rate(RULES, true);
        assertEquals(0, empty.balance());
        assertEquals(9, empty.exhaustion());
        var fed = empty.meal(RULES);
        assertEquals(Long.MAX_VALUE, fed.exhaustion());
        assertEquals(4 * Energy.SCALE, fed.at(500).balance());
        assertEquals(504, fed.at(500).rate(RULES, false).exhaustion());
        assertEquals(10 * Energy.SCALE, fed.meal(RULES).meal(RULES).balance());
    }

    @Test
    void birthUsesInclusiveLimitsAndParentKeepsOddSubunit() {
        var minimum = Energy.hunter(6, RULES, 10, false);
        assertTrue(minimum.eligible(RULES, 1));
        assertFalse(minimum.eligible(RULES, 2));
        assertFalse(minimum.at(11).eligible(RULES, 0));
        var odd = new Energy(minimum.balance() + 1, minimum.rate(), 10);
        assertEquals(3 * Energy.SCALE, odd.share());
        assertEquals(odd.share() + 1, odd.afterBirth().balance());
        assertEquals(14, odd.afterBirth().exhaustion());
        assertThrows(IllegalStateException.class, () -> new Energy(1, 1, 0).afterBirth());
    }

    @Test
    void elapsedCostAndDeadlinesCannotWrap() {
        var late = new Energy(Long.MAX_VALUE, 2, Long.MAX_VALUE - 1);
        assertEquals(Long.MAX_VALUE, late.exhaustion());
        assertEquals(Long.MAX_VALUE - 2, late.at(Long.MAX_VALUE).balance());
        assertEquals(0, new Energy(12, 3, 0).at(Long.MAX_VALUE).balance());
        assertEquals(10 * Energy.SCALE, late.meal(RULES).balance());
    }

    @Test
    void birthDrawDependsOnSeedAnimalAndOpportunityAndFallsWithCrowding() {
        long draws = draws(9, 12, 2);
        assertNotEquals(0, draws);
        assertNotEquals(-1, draws);
        assertNotEquals(draws, draws(10, 12, 2));
        assertNotEquals(draws, draws(9, 13, 2));
        assertEquals(-1, draws(9, 12, 0));
        assertEquals(0, draws(9, 12, 4));
        assertEquals(draws, draws & draws(9, 12, 1));
        assertNotEquals(draws, draws(9, 12, 1));
        assertEquals(draws, draws(9, 12, 2));
    }

    private static long draws(long seed, long id, int nearby) {
        long bits = 0;
        for (int ordinal = 0; ordinal < Long.SIZE; ordinal++) {
            if (Energy.preyBirth(seed, id, ordinal, RULES, nearby)) {
                bits |= 1L << ordinal;
            }
        }
        return bits;
    }
}
