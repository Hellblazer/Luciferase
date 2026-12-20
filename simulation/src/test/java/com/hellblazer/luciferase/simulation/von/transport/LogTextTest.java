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
import static org.junit.jupiter.api.Assertions.assertSame;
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
    void formatCharactersThatReorderOrHideTextAreReplaced() {
        // U+202E right-to-left override, U+200B zero-width space, U+2066 left-to-right isolate.
        assertEquals("a?b?c?d", LogText.bounded("a\u202Eb\u200Bc\u2066d"));
    }

    @Test
    void aCutNeverSplitsASurrogatePair() {
        var emoji = new String(Character.toChars(0x1F600));          // one code point, two chars
        // The pair straddles the limit: chars 79 and 80 (0-based).
        var text = "x".repeat(LogText.MAX_LOGGED_CHARS - 1) + emoji + "tail";
        var cut = LogText.bounded(text);
        assertEquals("x".repeat(LogText.MAX_LOGGED_CHARS - 1) + "...", cut, "the whole pair is dropped, not half of it");
        // A pair that fits is kept whole.
        var fits = "x".repeat(LogText.MAX_LOGGED_CHARS - 2) + emoji + "tail";
        assertEquals("x".repeat(LogText.MAX_LOGGED_CHARS - 2) + emoji + "...", LogText.bounded(fits));
        // A lone surrogate is not valid text and is replaced.
        assertEquals("a?b", LogText.bounded("a\uD800b"));
    }

    @Test
    void longTextIsCutAndMarked() {
        var cut = LogText.bounded("x".repeat(10_000));
        assertEquals(LogText.MAX_LOGGED_CHARS + 3, cut.length());
        assertTrue(cut.endsWith("..."));
        var exactly = "exactly";
        assertSame(exactly, LogText.bounded(exactly), "text that needs no change is returned as it is, not copied");
    }

    @Test
    void aLoggedCopyOfAThrowableKeepsTheStackAndBoundsTheMessagesOfTheWholeChain() {
        var cause = new IllegalArgumentException("inner\nforged " + "y".repeat(5_000));
        var original = new IllegalStateException("outer\nforged " + "x".repeat(10_000), cause);
        var copy = LogText.loggable(original);
        assertTrue(copy.getMessage().startsWith("java.lang.IllegalStateException: outer?forged "), copy.getMessage());
        assertTrue(copy.getMessage().length() < 200, "bounded: " + copy.getMessage().length());
        assertFalse(copy.getMessage().contains("\n"));
        assertEquals("java.lang.IllegalArgumentException: inner?forged " + "y".repeat(LogText.MAX_LOGGED_CHARS - 13) + "...",
                     copy.getCause().getMessage());
        assertEquals(original.getStackTrace().length, copy.getStackTrace().length);
        assertEquals(original.getStackTrace()[0], copy.getStackTrace()[0]);
        assertEquals(null, LogText.loggable(null));
    }

    @Test
    void nullIsWrittenAsNull() {
        assertEquals("null", LogText.bounded(null));
    }
}
