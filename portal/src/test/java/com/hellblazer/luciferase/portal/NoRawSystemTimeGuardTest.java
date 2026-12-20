/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.portal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard for the deterministic-time rule (Luciferase-c79fg): production code in this module reads time through an
 * injected {@code com.hellblazer.luciferase.common.time.Clock}, never through {@code System.currentTimeMillis()} or
 * {@code System.nanoTime()}. The test scans {@code src/main/java} (comments and string literals excluded, method
 * references included) and fails for each file that names either call and is not in {@link #ALLOWLIST}.
 *
 * <p>It also fails when an allowlist entry is stale, when fewer files are scanned than {@link #MIN_FILES} (the scan is
 * not looking at the sources), and when its own scanner misses a call in a sample.
 */
@Timeout(60)
class NoRawSystemTimeGuardTest {

    /** Path of a file under src/main/java (with '/') to the reason it may keep a raw call. Add only with a reason. */
    private static final Map<String, String> ALLOWLIST = Map.of();

    /** The module has 116 main sources; fewer than this means the scan is not seeing them. */
    private static final int MIN_FILES = 100;

    private static final Pattern RAW_TIME =
    Pattern.compile("\\bSystem\\s*(?:\\.|::)\\s*(?:currentTimeMillis|nanoTime)\\b");

    @Test
    void mainSourcesReadNoRawSystemTime() throws IOException, URISyntaxException {
        var classes = Paths.get(NoRawSystemTimeGuardTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var sourceRoot = classes.getParent().getParent().resolve("src/main/java");
        assertTrue(Files.isDirectory(sourceRoot), "no source directory at " + sourceRoot);

        var scanned = 0;
        var offenders = new ArrayList<String>();
        var seenAllowlisted = new ArrayList<String>();
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                scanned++;
                var relative = sourceRoot.relativize(file).toString().replace('\\', '/');
                var hits = rawCalls(Files.readString(file));
                if (hits == 0) {
                    continue;
                }
                if (ALLOWLIST.containsKey(relative)) {
                    seenAllowlisted.add(relative);
                } else {
                    offenders.add(relative + " (" + hits + ")");
                }
            }
        }
        for (var entry : ALLOWLIST.keySet()) {
            if (!seenAllowlisted.contains(entry)) {
                offenders.add(entry + " (stale allowlist entry: the file is gone or has no raw call)");
            }
        }

        assertTrue(scanned >= MIN_FILES, "scanned only " + scanned + " files under " + sourceRoot + "; expected at least "
                                         + MIN_FILES);
        assertTrue(offenders.isEmpty(),
                   "raw System.currentTimeMillis()/nanoTime() in production code; inject a Clock instead:\n  "
                   + String.join("\n  ", offenders));
    }

    @Test
    void scannerFindsCallsAndIgnoresCommentsAndStrings() {
        var code = """
        class Sample {
            // System.nanoTime() in a line comment
            /* System.currentTimeMillis() in a block comment */
            /** {@code System.nanoTime()} in javadoc */
            String s = "System.nanoTime()";
            String t = "http://example.org/" + System.nanoTime();
            long a = System.currentTimeMillis();
            long b = System . nanoTime();
            java.util.function.LongSupplier c = System::nanoTime;
            char q = '"'; long d = System.nanoTime();
        }
        """;
        assertEquals(5, rawCalls(code));
        assertEquals(0, rawCalls("long x = clock.nanoTime(); // System.nanoTime()"));
    }

    /** Counts the raw calls in Java source, skipping comments, string literals, text blocks and char literals. */
    static int rawCalls(String source) {
        var code = new StringBuilder(source.length());
        var i = 0;
        var n = source.length();
        while (i < n) {
            var c = source.charAt(i);
            if (source.startsWith("//", i)) {
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (source.startsWith("/*", i)) {
                var end = source.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                code.append(' ');
            } else if (source.startsWith("\"\"\"", i)) {
                var end = source.indexOf("\"\"\"", i + 3);
                while (end > 0 && source.charAt(end - 1) == '\\') {
                    end = source.indexOf("\"\"\"", end + 1);
                }
                i = end < 0 ? n : end + 3;
                code.append(' ');
            } else if (c == '"' || c == '\'') {
                i++;
                while (i < n && source.charAt(i) != c && source.charAt(i) != '\n') {
                    i += source.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
                code.append(' ');
            } else {
                code.append(c);
                i++;
            }
        }
        var matcher = RAW_TIME.matcher(code);
        var count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
