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
 * text to {@link #MAX_LOGGED_CHARS} (never inside a surrogate pair) and replaces control characters, Unicode
 * line and paragraph separators, and format characters (bidirectional overrides, zero-width characters), so a
 * peer can neither flood the log, forge a line in it, nor reorder how a line reads.
 *
 * @author hal.hildebrand
 */
public final class LogText {

    /** Longest piece of peer-supplied text that is written to a log line. */
    public static final int MAX_LOGGED_CHARS = 80;

    private LogText() {
    }

    /** Deepest cause chain {@link #loggable} copies. */
    private static final int MAX_CAUSE_DEPTH = 5;

    /**
     * A copy of {@code t} that is safe to pass to a logger as the throwable: same stack trace, but the message is
     * {@code "<class name>: <bounded message>"} and the cause chain is copied the same way (to a depth of
     * five), so a stack trace never prints a peer-influenced message at its full length or with its control
     * characters. The copy is a {@link LoggedThrowable}; the original class name is in its message.
     */
    public static Throwable loggable(Throwable t) {
        return loggable(t, 0);
    }

    private static Throwable loggable(Throwable t, int depth) {
        if (t == null) {
            return null;
        }
        var cause = depth + 1 < MAX_CAUSE_DEPTH ? loggable(t.getCause(), depth + 1) : null;
        var copy = new LoggedThrowable(t.getClass().getName() + ": " + bounded(t.getMessage()), cause);
        copy.setStackTrace(t.getStackTrace());
        return copy;
    }

    /** What {@link #loggable} returns: the original's stack trace and a bounded description of it. */
    public static final class LoggedThrowable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        LoggedThrowable(String message, Throwable cause) {
            super(message, cause, false, true);   // no suppressed exceptions; the stack trace is set by the caller
        }
    }

    /**
     * @return {@code "null"} for null, else the text cut to {@link #MAX_LOGGED_CHARS} (with "..." added when
     * cut, and never inside a surrogate pair) and with every character of the classes Cc, Cf, Cs, Zl and Zp
     * (control, format, a lone surrogate, line separator, paragraph separator; these include U+0085, U+2028,
     * U+2029, U+202E and U+200B) replaced by '?'
     */
    public static String bounded(String text) {
        if (text == null) {
            return "null";
        }
        String cut = text;
        if (text.length() > MAX_LOGGED_CHARS) {
            int end = MAX_LOGGED_CHARS;
            if (Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) {
                end--;   // do not split a pair
            }
            cut = text.substring(0, end) + "...";
        }
        StringBuilder out = null;   // allocated only when a character has to be replaced: this runs on hot log paths
        int i = 0;
        while (i < cut.length()) {
            int cp = cut.codePointAt(i);
            int len = Character.charCount(cp);
            int type = Character.getType(cp);   // SURROGATE only for a surrogate that is not half of a valid pair
            boolean replace = type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                              || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            if (replace) {
                if (out == null) {
                    out = new StringBuilder(cut.length()).append(cut, 0, i);
                }
                out.append('?');
            } else if (out != null) {
                out.append(cut, i, i + len);
            }
            i += len;
        }
        return out == null ? cut : out.toString();
    }
}
