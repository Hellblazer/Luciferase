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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Source guard for the log hygiene of Luciferase-irh: a log call in {@code von/} or {@code ghost/} must not print
 * text a peer can make long or full of control characters without {@link LogText#bounded} or
 * {@link LogText#loggable}. Per call to {@code log.trace/debug/info/warn/error} it flags
 * <ul>
 *   <li>{@code getMessage()} or {@code getLocalizedMessage()};</li>
 *   <li>an identifier named {@code entityId}, {@code contentValue}, {@code snapContent}, {@code reason},
 *       {@code queryType} or {@code responseData} (which also matches the accessor of that name);</li>
 *   <li>a caught exception passed as the last argument (a variable named {@code e}, {@code e1}, {@code e2},
 *       {@code ex}, {@code exc}, {@code t}, {@code th}, {@code err}, {@code error} or {@code cause});</li>
 * </ul>
 * unless an enclosing call in the same log call's arguments is {@code bounded(..)} or {@code loggable(..)}.
 * <p>
 * Limits: it reads text, not types. A logger that is not called {@code log}, a wire string held in a variable
 * with another name, an id reached through a getter such as {@code ghost.id()}, and a log call built from a
 * helper are not seen. {@code WireTextLogHygieneTest} (in {@code von/}) drives six real handler paths with a
 * hostile value; this guard is what notices a removed {@code bounded(..)} anywhere else in the two packages. The sites in {@link #SOCKET_AND_LOCAL_SITES} log socket I/O failures, a Fireflies member id or the
 * local write-ahead log; none carries wire text. Each entry must still match a call, so the list cannot go stale.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class WireTextLogSourceGuardTest {

    /** File name, then the start of the log call's message text. */
    private static final Set<String> SOCKET_AND_LOCAL_SITES = Set.of(
        "SocketServer.java|Socket error in accept loop",
        "SocketServer.java|IO error accepting connection",
        "SocketServer.java|IO error reading from client {}",
        "SocketServer.java|Error closing client socket",
        "SocketServer.java|Error closing client socket during shutdown",
        "SocketTransport.java|Error closing SocketTransport",
        "CrashDetectionCoordinator.java|Could not map departed member {} to a node id; skipping crash dispatch");

    private static final Pattern LOG_CALL = Pattern.compile("\\blog\\.(trace|debug|info|warn|error)\\(");
    private static final Pattern RISKY = Pattern.compile(
        "\\b(getMessage|getLocalizedMessage|entityId|contentValue|snapContent|reason|queryType|responseData)\\b");
    private static final Pattern LAST_EXCEPTION = Pattern.compile(
        ",\\s*(e|e1|e2|ex|exc|t|th|err|error|cause)\\s*$");

    /** One log call: where it starts and its text between the parentheses. */
    record Call(int line, String args) {
        /** The start of the message text, or "" when the first argument is not a literal. */
        String message() {
            var m = Pattern.compile("^\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(args);
            return m.find() ? m.group(1) : "";
        }
    }

    /** Remove comments, keeping string and character literals as they are. */
    static String stripComments(String s) {
        var out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < s.length() && s.charAt(j) != c) {
                    j += s.charAt(j) == '\\' ? 2 : 1;
                }
                out.append(s, i, Math.min(j + 1, s.length()));
                i = j + 1;
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                while (i < s.length() && s.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                int end = s.indexOf("*/", i + 2);
                int stop = end < 0 ? s.length() : end + 2;
                for (int k = i; k < stop; k++) {
                    out.append(s.charAt(k) == '\n' ? '\n' : ' ');   // keep line numbers
                }
                i = stop;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    static List<Call> logCalls(String source) {
        var src = stripComments(source);
        var calls = new ArrayList<Call>();
        var m = LOG_CALL.matcher(src);
        while (m.find()) {
            int depth = 1;
            int j = m.end();
            while (j < src.length() && depth > 0) {
                char c = src.charAt(j);
                if (c == '"') {
                    j++;
                    while (j < src.length() && src.charAt(j) != '"') {
                        j += src.charAt(j) == '\\' ? 2 : 1;
                    }
                } else if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                j++;
            }
            int line = (int) src.substring(0, m.start()).chars().filter(ch -> ch == '\n').count() + 1;
            calls.add(new Call(line, src.substring(m.end(), Math.max(m.end(), j - 1))));
        }
        return calls;
    }

    /** The arguments with the text of every string literal blanked, so words inside a message do not match. */
    private static String blankStrings(String args) {
        return Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"").matcher(args).replaceAll(r -> "\"" + " ".repeat(r.group().length() - 2) + "\"");
    }

    /** True when an enclosing call, within the arguments, is {@code bounded(..)} or {@code loggable(..)}. */
    private static boolean wrapped(String args, int pos) {
        var open = new ArrayList<Integer>();
        for (int j = 0; j < pos; j++) {
            char c = args.charAt(j);
            if (c == '"') {
                j++;
                while (j < pos && args.charAt(j) != '"') {
                    j++;
                }
            } else if (c == '(') {
                open.add(j);
            } else if (c == ')' && !open.isEmpty()) {
                open.remove(open.size() - 1);
            }
        }
        for (int p : open) {
            if (Pattern.compile("\\b(bounded|loggable)$").matcher(args.substring(0, p).stripTrailing()).find()) {
                return true;
            }
        }
        return false;
    }

    static boolean printsUnboundedPeerText(Call call) {
        var args = blankStrings(call.args());
        var m = RISKY.matcher(args);
        while (m.find()) {
            if (!wrapped(args, m.start())) {
                return true;
            }
        }
        return LAST_EXCEPTION.matcher(args).find();
    }

    static Path mainSourceDir(String pkg) {
        var rel = Path.of("src/main/java/com/hellblazer/luciferase/simulation").resolve(pkg);
        for (var base : List.of(Path.of(""), Path.of("simulation"))) {
            if (Files.isDirectory(base.resolve(rel))) {
                return base.resolve(rel);
            }
        }
        throw new AssertionError("cannot find " + rel + " from " + Path.of("").toAbsolutePath());
    }

    @Test
    void everyLogCallThatPrintsPeerTextIsBoundedOrListed() throws IOException {
        var unlisted = new ArrayList<String>();
        var used = new TreeSet<String>();
        int files = 0;
        int calls = 0;
        for (var pkg : List.of("von", "ghost")) {
            try (Stream<Path> walk = Files.walk(mainSourceDir(pkg))) {
                for (var file : walk.filter(f -> f.toString().endsWith(".java")).toList()) {
                    files++;
                    for (var call : logCalls(Files.readString(file))) {
                        calls++;
                        if (!printsUnboundedPeerText(call)) {
                            continue;
                        }
                        var key = file.getFileName() + "|" + call.message();
                        if (SOCKET_AND_LOCAL_SITES.contains(key)) {
                            used.add(key);
                        } else {
                            unlisted.add(file + ":" + call.line() + " " + call.message());
                        }
                    }
                }
            }
        }
        // Non-vacuity: the two packages hold dozens of files and some two hundred log calls.
        assertTrue(files >= 60, "files examined: " + files);
        assertTrue(calls >= 150, "log calls examined: " + calls);
        assertEquals(List.of(), unlisted, "log calls that print peer text without LogText.bounded or loggable");
        assertEquals(new TreeSet<>(SOCKET_AND_LOCAL_SITES), used, "every listed site must still exist and still be flagged");
    }

    private static boolean flags(String logCall) {
        var calls = logCalls("class A { void f() { " + logCall + " } }");
        assertEquals(1, calls.size(), logCall);
        return printsUnboundedPeerText(calls.get(0));
    }

    @Test
    void theDetectorFlagsUnboundedPeerTextAndAcceptsBoundedText() {
        assertTrue(flags("log.warn(\"x {}\", e.getMessage());"));
        assertTrue(flags("log.warn(\"x {}\", ghost.entityId());"));
        assertTrue(flags("log.warn(\"x {}\", String.valueOf(entityId));"));
        assertTrue(flags("log.warn(\"x {}\", tg.contentValue());"));
        assertTrue(flags("log.warn(\"x {}\", migration.reason());"));
        assertTrue(flags("log.warn(\"x {}\", query.queryType());"));
        assertTrue(flags("log.error(\"x {}\", id, e);"), "a caught exception passed raw");
        assertTrue(flags("log.warn(\"x {}\", LogText.bounded(e.getMessage()), e);"), "the raw exception still counts");

        assertEquals(false, flags("log.warn(\"x {}\", LogText.bounded(e.getMessage()));"));
        assertEquals(false, flags("log.warn(\"x {}\", LogText.bounded(String.valueOf(entityId)));"));
        assertEquals(false, flags("log.error(\"x {}\", id, LogText.loggable(e));"));
        assertEquals(false, flags("log.warn(\"the entityId and reason in a message are only words {}\", id);"));
        assertEquals(false, flags("log.debug(\"x {}\", transport.getLocalId());"));
    }

    @Test
    void commentsAreIgnoredAndLiteralsAreKept() {
        assertEquals(1, logCalls("class A { void f() { /* log.warn(\"a\", e.getMessage()); */ log.info(\"http://x {}\", 1); } }").size());
        assertEquals(0, logCalls("class A { // log.warn(\"a\", e.getMessage());\n }").size());
    }
}
