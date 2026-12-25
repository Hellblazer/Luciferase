/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * What a test body throws on the FX thread has to fail the test that called it.
 *
 * @author hal.hildebrand
 */
class JavaFXTestBaseTest extends JavaFXTestBase {

    @Test
    void whatTheFxThreadThrowsReachesTheCaller() {
        var assertion = assertThrows(AssertionError.class,
                                     () -> runOnFxThreadAndWait(() -> fail("thrown on the FX thread")));
        assertEquals("thrown on the FX thread", assertion.getMessage());

        var exception = assertThrows(IllegalStateException.class, () -> runOnFxThreadAndWait(() -> {
            throw new IllegalStateException("thrown on the FX thread");
        }));
        assertEquals("thrown on the FX thread", exception.getMessage());
    }

    @Test
    void aThrowableThatIsNeitherErrorNorExceptionFailsTheCallerToo() {
        var odd = new Throwable("neither");

        var assertion = assertThrows(AssertionError.class, () -> runOnFxThreadAndWait(() -> sneakyThrow(odd)));

        assertSame(odd, assertion.getCause());
    }

    /** Throws anything from a Runnable; bytecode from other JVM languages can do the same without the trick. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }
}
