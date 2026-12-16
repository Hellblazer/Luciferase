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
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.commons.support.HierarchyTraversalMode;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard for the performance-test gating rule (Luciferase-vsgz8).
 *
 * <p>The only gate for performance tests is JUnit {@code @Tag("performance")}: the root pom excludes the group from
 * the default cycle and the {@code -Pperformance} profile selects it. A test class that looks like a performance test
 * (name ends in {@code PerformanceTest}, {@code PerformanceProfilerTest} or {@code StressTest}, or contains
 * {@code Benchmark}) and has test methods, but carries no tag, is gated only by a filename exclude in the pom, so
 * {@code -Pperformance} can never run it. This test fails for each such class unless it is in {@link #ALLOWLIST}.
 *
 * <p>The tag counts when it is on the class (including an inherited tag) or on every test method of the class.
 */
class PerformanceTagGuardTest {

    private static final String GROUP = "performance";

    /** Simple class name to the reason it may stay untagged. Add an entry only with a written reason. */
    private static final Map<String, String> ALLOWLIST = Map.of(
        "ConcurrentKNNStressTest",
        "Runs in the default cycle today with no gate: a thread-safety check with bounded runtime, not a timing "
        + "assertion. Tagging it would remove it from the default run (Luciferase-vsgz8).",
        "PrismStressTest",
        "Runs in the default cycle today with no gate and a @Timeout per test. Tagging it would remove it from the "
        + "default run (Luciferase-vsgz8).");

    /** Fewer matching classes than this means the scan found the wrong directory, not a clean tree. */
    private static final int MIN_NAMED_CLASSES = 5;

    @Test
    void namedPerformanceClassesWithTestsAreTagged() throws Exception {
        var root = Paths.get(PerformanceTagGuardTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var named = 0;
        var withTests = 0;
        var untagged = new ArrayList<String>();
        for (var name : classNames(root)) {
            var simple = name.substring(name.lastIndexOf('.') + 1);
            if (!looksLikePerformanceTest(simple)) {
                continue;
            }
            named++;
            Class<?> clazz;
            try {
                clazz = Class.forName(name, false, PerformanceTagGuardTest.class.getClassLoader());
            } catch (LinkageError | ClassNotFoundException e) {
                untagged.add(name + " (cannot be loaded for inspection: " + e + ")");
                continue;
            }
            var testMethods = testMethods(clazz);
            if (testMethods.isEmpty()) {
                continue;
            }
            withTests++;
            if (ALLOWLIST.containsKey(simple) || isTagged(clazz, testMethods)) {
                continue;
            }
            untagged.add(name);
        }
        assertTrue(named >= MIN_NAMED_CLASSES,
                   "scan found only " + named + " performance-named classes under " + root + "; expected at least "
                   + MIN_NAMED_CLASSES + " (scan is not looking at the compiled test classes)");
        assertTrue(untagged.isEmpty(),
                   untagged.size() + " of " + withTests + " performance-named test classes (" + named
                   + " named) lack @Tag(\"" + GROUP + "\") and are not allowlisted:\n  "
                   + String.join("\n  ", untagged.stream().sorted().toList()));
    }

    private static boolean looksLikePerformanceTest(String simple) {
        return simple.endsWith("PerformanceTest") || simple.endsWith("PerformanceProfilerTest")
        || simple.endsWith("StressTest") || simple.contains("Benchmark");
    }

    private static List<Method> testMethods(Class<?> clazz) {
        var methods = new ArrayList<Method>();
        for (var annotation : List.of(Test.class, ParameterizedTest.class, RepeatedTest.class, TestFactory.class)) {
            methods.addAll(AnnotationSupport.findAnnotatedMethods(clazz, annotation, HierarchyTraversalMode.TOP_DOWN));
        }
        return methods;
    }

    private static boolean isTagged(Class<?> clazz, List<Method> testMethods) {
        if (AnnotationSupport.findRepeatableAnnotations(clazz, Tag.class).stream().anyMatch(t -> GROUP.equals(t.value()))) {
            return true;
        }
        return testMethods.stream()
                          .allMatch(m -> AnnotationSupport.findRepeatableAnnotations(m, Tag.class)
                                                          .stream()
                                                          .anyMatch(t -> GROUP.equals(t.value())));
    }

    private static List<String> classNames(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".class"))
                        .map(p -> root.relativize(p).toString())
                        .map(s -> s.substring(0, s.length() - ".class".length()).replace('/', '.'))
                        .filter(s -> s.indexOf('$') < 0)
                        .toList();
        }
    }
}
