// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class ControllerThreadsTest {

    /** Refused when it is made, not at the first wait that asks. */
    @Test
    void ofRefusesAControllerThatCannotSayWhichThreadsRunItsEvents() {
        // isCalledFromEvent() is the interface's own here, which a controller need not replace
        var controller = mock(Controller.class, CALLS_REAL_METHODS);

        var refused = assertThrows(IllegalArgumentException.class, () -> ControllerThreads.of(controller));

        assertTrue(refused.getMessage().contains("isCalledFromEvent"), refused.getMessage());
        assertInstanceOf(UnsupportedOperationException.class, refused.getCause());
    }
}
