/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.von.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LogText#bounded}: text from a peer must not be able to forge or flood a log line (Luciferase-irh).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class LogTextTest {

    @Test
    void controlCharactersAndUnicodeLineSeparatorsAreReplaced() {
        // U+0085 (next line), U+2028 (line separator) and U+2029 (paragraph separator) are not ASCII control
        // characters; a pattern that only covers \\p{Cntrl} lets them through.
        var text = "a\n\r\t\u0000b\u0085c\u2028d\u2029e";
        assertEquals("a????b?c?d?e", LogText.bounded(text));
        for (char c : LogText.bounded(text).toCharArray()) {
            assertFalse(Character.getType(c) == Character.CONTROL || Character.getType(c) == Character.LINE_SEPARATOR
                        || Character.getType(c) == Character.PARAGRAPH_SEPARATOR, "left in: U+" + Integer.toHexString(c));
        }
    }

    @Test
    void longTextIsCutAndMarked() {
        var cut = LogText.bounded("x".repeat(10_000));
        assertEquals(LogText.MAX_LOGGED_CHARS + 3, cut.length());
        assertTrue(cut.endsWith("..."));
        assertEquals("exactly", LogText.bounded("exactly"));
    }

    @Test
    void nullIsWrittenAsNull() {
        assertEquals("null", LogText.bounded(null));
    }
}
