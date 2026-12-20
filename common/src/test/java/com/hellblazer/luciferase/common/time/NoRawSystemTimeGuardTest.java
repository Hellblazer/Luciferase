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
package com.hellblazer.luciferase.common.time;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one guard for the deterministic-time rule (Luciferase-c79fg): production code reads time through an injected
 * {@link Clock}. The test reads the module list of the root {@code pom.xml}, scans {@code src/main/java} of every
 * module, and counts each read of the wall clock or the monotonic clock that does not go through a {@code Clock}:
 * <ul>
 * <li>{@code System.currentTimeMillis} and {@code System.nanoTime}, as a call or a method reference, and a static
 * import of either or of {@code java.lang.System.*};</li>
 * <li>{@code now(...)} of {@code Instant}, {@code LocalDateTime}, {@code LocalDate}, {@code LocalTime},
 * {@code ZonedDateTime}, {@code OffsetDateTime}, {@code OffsetTime}, {@code Year}, {@code YearMonth} and
 * {@code MonthDay}, called with no argument or any argument other than a variable whose name contains
 * {@code clock}, referenced as {@code Type::now}, or imported statically ({@code import static java.time.Type.now}
 * or {@code Type.*});</li>
 * <li>{@code import static java.time.Clock.*};</li>
 * <li>{@code new Date()}, {@code Calendar.getInstance(...)} and {@code GregorianCalendar};</li>
 * <li>{@code Clock.systemUTC} and {@code Clock.systemDefaultZone}, called or referenced; {@code java.time.Clock.system}
 * and {@code java.time.Clock.tick*} spelled out; and, unqualified, {@code Clock.system(zone)} with an argument and
 * {@code Clock.tick*} (common's {@code Clock.system()} takes no argument and is not matched);</li>
 * <li>{@code getRuntimeMXBean().getUptime()} and {@code getStartTime()}, {@code RuntimeMXBean::getUptime} and
 * {@code ::getStartTime}, and {@code startInstant}. A runtime bean held in a variable is not matched, nor is
 * reflection.</li>
 * </ul>
 * Comments, string literals, text blocks and char literals are skipped.
 *
 * <p>{@link #ALLOWED} maps a file to the exact number of reads it may keep. A count above the allowance fails, and so
 * does a count below it (the entry is then stale and must shrink), so an allowance can only go down. Only
 * {@code Clock.java}, which is the system clock, and lucien, whose conversion is bead {@code Luciferase-mt7hi}, appear
 * in it; every other module is held at zero.
 *
 * <p>The test also fails when a module in the root pom is missing its sources or yields fewer files than
 * {@link #MIN_FILES}, so a scan that sees nothing cannot pass.
 */
@Timeout(60)
class NoRawSystemTimeGuardTest {

    /** Module path plus file path under src/main/java, to the exact count of raw reads that file keeps. */
    private static final Map<String, Integer> ALLOWED = new LinkedHashMap<>();

    static {
        // The system clock itself: it is where the platform's time is read for everyone else.
        ALLOWED.put("common/com/hellblazer/luciferase/common/time/Clock.java", 3);
        // lucien: remaining conversion tracked by Luciferase-mt7hi. Lower an entry as a file is converted; delete it at 0.
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/AbstractSpatialIndex.java", 3);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/StackBasedTreeBuilder.java", 6);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/DeferredSubdivisionManager.java", 5);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/FineGrainedLockingStrategy.java", 3);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/FrameManager.java", 2);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/forest/TreeMetadata.java", 1);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/forest/TreeNode.java", 6);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/forest/TreeLocation.java", 2);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/forest/DynamicForestManager.java", 3);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/entity/EntityLifecycleManager.java", 4);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/occlusion/DsocController.java", 1);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/DefaultParallelBalancer.java", 2);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/ButterflyViolationAggregator.java", 2);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/LocalBalancePhase.java", 4);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/DistributedViolationAggregator.java", 6);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/fault/NoOpRecoveryImpl.java", 4);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/balancing/fault/ForestMonitor.java", 1);
        ALLOWED.put("lucien/com/hellblazer/luciferase/lucien/profiler/SpatialIndexProfiler.java", 2);
    }

    /** Fewest main sources a module must yield; below it the scan is not seeing the module. grpc has none. */
    private static final Map<String, Integer> MIN_FILES = Map.of("common", 15, "grpc", 0, "lucien", 250,
                                                                 "lucien-distributed", 10, "portal", 100,
                                                                 "simulation", 280, "sentry", 15, "render", 190);

    private static final String TIME_TYPES =
    "(?:Instant|LocalDateTime|LocalDate|LocalTime|ZonedDateTime|OffsetDateTime|OffsetTime|Year|YearMonth|MonthDay)";

    private static final List<Pattern> RAW_TIME = List.of(
    // System.currentTimeMillis / nanoTime, as a call or a method reference
    Pattern.compile("\\bSystem\\s*(?:\\.|::)\\s*(?:currentTimeMillis|nanoTime)\\b"),
    // import static java.lang.System.*
    Pattern.compile("\\bimport\\s+static\\s+java\\s*\\.\\s*lang\\s*\\.\\s*System\\s*\\.\\s*\\*"),
    // Type.now(...) with no argument or with a zone, unless the argument is a clock the class was given
    Pattern.compile("\\b" + TIME_TYPES + "\\s*\\.\\s*now\\s*\\((?!\\s*(?:this\\s*\\.\\s*)?\\w*[cC]lock\\w*\\s*\\))"),
    // Type::now
    Pattern.compile("\\b" + TIME_TYPES + "\\s*::\\s*now\\b"),
    // import static java.time.<Type>.now or .*, and java.time.Clock.* (a named Clock import is caught below)
    Pattern.compile("\\bimport\\s+static\\s+java\\s*\\.\\s*time\\s*\\.\\s*(?:" + TIME_TYPES
                    + "\\s*\\.\\s*(?:\\*|now)|Clock\\s*\\.\\s*\\*)"),
    Pattern.compile("\\bnew\\s+(?:java\\s*\\.\\s*util\\s*\\.\\s*)?Date\\s*\\(\\s*\\)"),
    // Clock.systemUTC / systemDefaultZone, called or referenced (common's Clock has neither)
    Pattern.compile("\\bClock\\s*(?:\\.|::)\\s*(?:systemUTC|systemDefaultZone)\\b"),
    // java.time.Clock.system(zone), called or referenced, spelled out
    Pattern.compile("\\bjava\\s*\\.\\s*time\\s*\\.\\s*Clock\\s*(?:\\.|::)\\s*(?:system(?!UTC\\b|DefaultZone\\b)|tick)"),
    Pattern.compile("\\bCalendar\\s*\\.\\s*getInstance\\s*\\("),
    Pattern.compile("\\bGregorianCalendar\\b"),
    // java.time.Clock.system(zone) with an argument (common's Clock.system() takes none) and the tick factories
    Pattern.compile("(?<![\\w.])Clock\\s*\\.\\s*system\\s*\\((?!\\s*\\))"),
    Pattern.compile("(?<![\\w.])Clock\\s*(?:\\.|::)\\s*tick\\w*\\b"),
    // JVM start time and uptime, read from the runtime bean or the process handle
    Pattern.compile("\\bgetRuntimeMXBean\\s*\\(\\s*\\)\\s*\\.\\s*get(?:Uptime|StartTime)\\b"),
    Pattern.compile("\\bRuntimeMXBean\\s*::\\s*get(?:Uptime|StartTime)\\b"),
    Pattern.compile("\\bstartInstant\\b"));

    @Test
    void everyModuleReadsTimeOnlyThroughAClockWithinItsAllowance() throws IOException, URISyntaxException {
        var root = repositoryRoot();
        var modules = modules(root);
        assertEquals(MIN_FILES.keySet(), Set.copyOf(modules),
                     "the module list of the root pom changed: give the new module a MIN_FILES entry");

        var failures = new ArrayList<String>();
        var seen = new LinkedHashMap<String, Integer>();
        for (var module : modules) {
            var sources = root.resolve(module).resolve("src/main/java");
            var scanned = 0;
            if (Files.isDirectory(sources)) {
                try (Stream<Path> files = Files.walk(sources)) {
                    for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                        scanned++;
                        var hits = rawReads(Files.readString(file));
                        if (hits > 0) {
                            seen.put(module + "/" + sources.relativize(file).toString().replace('\\', '/'), hits);
                        }
                    }
                }
            }
            if (scanned < MIN_FILES.get(module)) {
                failures.add(module + ": scanned " + scanned + " files, expected at least " + MIN_FILES.get(module));
            }
        }
        for (var entry : seen.entrySet()) {
            var allowed = ALLOWED.getOrDefault(entry.getKey(), 0);
            if (entry.getValue() > allowed) {
                failures.add(entry.getKey() + ": " + entry.getValue() + " raw time reads, " + allowed
                             + " allowed; inject a Clock instead");
            } else if (entry.getValue() < allowed) {
                failures.add(entry.getKey() + ": " + entry.getValue() + " raw time reads but " + allowed
                             + " allowed; lower the allowance to " + entry.getValue());
            }
        }
        for (var entry : ALLOWED.entrySet()) {
            if (!seen.containsKey(entry.getKey())) {
                failures.add(entry.getKey() + ": allowed " + entry.getValue()
                             + " but the file has none or is gone; delete the entry");
            }
        }
        assertTrue(failures.isEmpty(), "deterministic-time guard:\n  " + String.join("\n  ", failures));
    }

    @Test
    void scannerFindsEveryFormAndIgnoresCommentsAndStrings() {
        var code = """
        import static java.lang.System.*;
        import static java.lang.System.nanoTime;
        import static java.time.Instant.now;
        import static java.time.LocalDate.*;
        import static java.time.Clock.*;
        class Sample {
            // System.nanoTime() in a line comment
            /* Instant.now() in a block comment */
            /** {@code System.currentTimeMillis()} in javadoc */
            String s = "System.nanoTime() and new Date()";
            String t = "http://example.org/" + System.nanoTime();
            long a = System.currentTimeMillis();
            long b = System . nanoTime();
            java.util.function.LongSupplier c = System::nanoTime;
            char q = '"'; long d = System.nanoTime();
            Object e = Instant.now();
            Object f = java.time.LocalDateTime.now();
            Object g = ZonedDateTime . now ( );
            Object h = new Date();
            Object i = new java.util.Date();
            Object j = java.time.Clock.systemUTC();
            Object k = Clock.systemDefaultZone();
            Object l = Calendar.getInstance();
            Object l2 = java.time.Clock.system(zone);
            Object l3 = Clock.system();
            Object q1 = Instant::now;
            java.util.function.Supplier<Object> q2 = LocalDateTime::now;
            java.util.function.Supplier<Object> q3 = Clock::systemUTC;
            java.util.function.Supplier<Object> q4 = java.time.Clock::systemDefaultZone;
            Object q5 = LocalDate.now(ZoneId.of("UTC"));
            Object q6 = LocalDateTime.now(this.clock);
            Object q7 = Instant.now(injectedClock);
            Object m = Instant.now(clock);
            Object n = LocalDate.now(zone);
            Object o = new Date(0L);
            Object p = clock.nanoTime();
            Object r1 = new GregorianCalendar();
            Object r2 = Clock.system(zone);
            Object r3 = Clock.tickMillis(zone);
            Object r4 = Clock.tick(base, step);
            java.util.function.Supplier<Object> r5 = Clock::tickSeconds;
            long r6 = ManagementFactory.getRuntimeMXBean().getUptime();
            long r7 = ManagementFactory.getRuntimeMXBean().getStartTime();
            java.util.function.ToLongFunction<RuntimeMXBean> r8 = RuntimeMXBean::getUptime;
            Object r9 = ProcessHandle.current().info().startInstant();
            Object r11 = java.time.Clock.tickSeconds(zone);
            Object r10 = ManagementFactory.getRuntimeMXBean().getName();
        }
        """;
        // five imports, five System reads, three no-arg now(), two Dates, systemUTC, systemDefaultZone, Calendar,
        // java.time.Clock.system(zone), four method references, now(ZoneId.of(..)) and now(zone), then ten more:
        // GregorianCalendar, Clock.system(zone), four tick factories (one a method reference, one qualified), the runtime bean's
        // uptime and start time (one a method reference) and startInstant; not counted: the injectable
        // Clock.system(), now(clock), now(this.clock), now(injectedClock) and getRuntimeMXBean().getName()
        assertEquals(5 + 5 + 3 + 2 + 3 + 1 + 4 + 1 + 1 + 10, rawReads(code));
        assertEquals(0, rawReads("long x = clock.nanoTime(); // System.nanoTime()"));
    }

    /** Counts raw time reads in Java source, skipping comments, string literals, text blocks and char literals. */
    static int rawReads(String source) {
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
        var count = 0;
        for (var pattern : RAW_TIME) {
            var matcher = pattern.matcher(code);
            while (matcher.find()) {
                count++;
            }
        }
        return count;
    }

    /** The directory holding the root pom: the parent of this module's directory. */
    private static Path repositoryRoot() throws URISyntaxException {
        var classes = Paths.get(NoRawSystemTimeGuardTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var moduleDir = classes.getParent().getParent();
        var root = moduleDir.getParent();
        assertTrue(Files.isRegularFile(root.resolve("pom.xml")), "no root pom.xml at " + root);
        return root;
    }

    private static List<String> modules(Path root) throws IOException {
        var pom = Files.readString(root.resolve("pom.xml"));
        var start = pom.indexOf("<modules>");
        var end = pom.indexOf("</modules>");
        assertTrue(start >= 0 && end > start, "the root pom has no <modules> section");
        var matcher = Pattern.compile("<module>\\s*([^<\\s]+)\\s*</module>").matcher(pom.substring(start, end));
        var modules = new ArrayList<String>();
        while (matcher.find()) {
            modules.add(matcher.group(1));
        }
        return modules;
    }
}
