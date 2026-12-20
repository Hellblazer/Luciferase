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

/**
 * Makes text that came from a remote peer safe to put in one log line (RDR-004, Luciferase-irh): it cuts the
 * text to {@link #MAX_LOGGED_CHARS} and replaces control characters and Unicode line and paragraph
 * separators, so a peer can neither flood the log nor forge a line in it.
 *
 * @author hal.hildebrand
 */
public final class LogText {

    /** Longest piece of peer-supplied text that is written to a log line. */
    public static final int MAX_LOGGED_CHARS = 80;

    private LogText() {
    }

    /**
     * @return {@code "null"} for null, else the text cut to {@link #MAX_LOGGED_CHARS} (with "..." added when
     * cut) and with every character of the classes Cc, Zl and Zp (control, line separator, paragraph separator,
     * which include U+0085, U+2028 and U+2029) replaced by '?'
     */
    public static String bounded(String text) {
        if (text == null) {
            return "null";
        }
        var cut = text.length() > MAX_LOGGED_CHARS ? text.substring(0, MAX_LOGGED_CHARS) + "..." : text;
        return cut.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]", "?");
    }
}
