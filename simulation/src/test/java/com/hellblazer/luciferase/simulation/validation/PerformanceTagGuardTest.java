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
package com.hellblazer.luciferase.simulation.validation;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.commons.support.HierarchyTraversalMode;

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guard for the performance-test gating rule (Luciferase-vsgz8), for this module (Luciferase-8znoq.73).
 *
 * <p>The only gate for performance tests is JUnit {@code @Tag("performance")}: the root pom excludes the group from
 * the default cycle and the {@code -Pperformance} profile selects it. Classes that run for many minutes also carry
 * {@code @Tag("performance-long")} and are selected by {@code -Pperformance-long} instead. A test class that looks
 * like a performance test (name ends in {@code PerformanceTest}, {@code PerformanceProfilerTest} or
 * {@code StressTest}, or contains {@code Benchmark}) and has test methods, but carries no {@code performance} tag, is
 * gated only by a filename exclude in the pom, so the performance profiles can never run it. This test fails for
 * each such class unless it is in {@link #ALLOWLIST}.
 *
 * <p>A tag counts when it is on the class (including an inherited tag) or on every test method of the class.
 * The test also fails when an allowlist entry is stale (class gone, has no tests, or is now tagged), when a class
 * is tagged {@code performance-long} without {@code performance}, when fewer classes are inspected than expected, and
 * when more classes than 0 cannot be loaded for inspection.
 */
class PerformanceTagGuardTest {

    private static final String GROUP = "performance";
    private static final String LONG_GROUP = "performance-long";

    /** Simple class name to the reason it may stay untagged. Add an entry only with a written reason. */
    private static final Map<String, String> ALLOWLIST = Map.of(
        "BubbleEntityStorePerformanceTest",
        "Split: the wall-clock bounds are separate @Tag(\"performance\") methods and the other methods check the ids "
        + "returned, so they stay in the default run and the class cannot carry the tag.",
        "OctreeBuilderBenchmark",
        "Split: the latency gates are a @Tag(\"performance\") method; the other method checks voxel coordinates and "
        + "stays in the default run.",
        "RegionStreamerBatchingBenchmark",
        "It asserts frame counts and buffer state and no time bound; simulation runs it in the default build.",
        "RegionStreamerPoolingBenchmark",
        "It asserts pool borrow, return and allocation counts and no time bound; simulation runs it in the default "
        + "build.",
        "GhostPhysicsPerformanceTest",
        "Split: the latency bound is the @Tag(\"performance\") testPerformanceTarget; the other methods check metric "
        + "counts and stay in the default run.");

    /** Fewer performance-named classes with test methods than this means the scan is not seeing the test classes. */
    private static final int MIN_CLASSES_WITH_TESTS = 15;

    /** Classes that cannot be loaded (for example a missing native binding) are listed, and capped here. */
    private static final int MAX_UNINSPECTABLE = 0;

    @Test
    void namedPerformanceClassesWithTestsAreTagged() throws Exception {
        var root = Paths.get(PerformanceTagGuardTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var named = 0;
        var withTests = new TreeMap<String, Class<?>>();
        var untagged = new ArrayList<String>();
        var uninspectable = new ArrayList<String>();
        var seenSimpleNames = new TreeMap<String, Boolean>(); // simple name -> has tests
        for (var name : classNames(root)) {
            var simple = name.substring(name.lastIndexOf('.') + 1);
            if (!looksLikePerformanceTest(simple)) {
                continue;
            }
            named++;
            Class<?> clazz;
            List<Method> testMethods;
            try {
                clazz = Class.forName(name, false, PerformanceTagGuardTest.class.getClassLoader());
                testMethods = testMethods(clazz);
            } catch (LinkageError | ClassNotFoundException e) {
                uninspectable.add(name + " (" + e + ")");
                continue;
            }
            seenSimpleNames.put(simple, !testMethods.isEmpty());
            if (testMethods.isEmpty()) {
                continue;
            }
            withTests.put(name, clazz);
            var tagged = hasTag(clazz, testMethods, GROUP);
            if (hasTag(clazz, testMethods, LONG_GROUP) && !tagged) {
                untagged.add(name + " (tagged " + LONG_GROUP + " but not " + GROUP + ")");
            } else if (!tagged && !ALLOWLIST.containsKey(simple)) {
                untagged.add(name);
            } else if (tagged && ALLOWLIST.containsKey(simple)) {
                untagged.add(name + " (allowlisted but now tagged: remove the allowlist entry)");
            }
        }
        for (var entry : ALLOWLIST.keySet()) {
            var hasTests = seenSimpleNames.get(entry);
            if (hasTests == null || !hasTests) {
                untagged.add(entry + " (stale allowlist entry: class missing or has no test methods)");
            }
        }
        assertTrue(withTests.size() >= MIN_CLASSES_WITH_TESTS,
                   "inspected only " + withTests.size() + " performance-named classes with test methods under " + root
                   + "; expected at least " + MIN_CLASSES_WITH_TESTS + " (" + named + " named). The scan is not"
                   + " looking at the compiled test classes.");
        assertTrue(uninspectable.size() <= MAX_UNINSPECTABLE,
                   uninspectable.size() + " performance-named classes could not be loaded for inspection (allowed "
                   + MAX_UNINSPECTABLE + "):\n  " + String.join("\n  ", uninspectable));
        assertTrue(untagged.isEmpty(),
                   untagged.size() + " problems among " + withTests.size() + " performance-named test classes ("
                   + named + " named); each needs @Tag(\"" + GROUP + "\") or an allowlist entry with a reason:\n  "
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

    private static boolean hasTag(Class<?> clazz, List<Method> testMethods, String group) {
        if (tagged(clazz, group)) {
            return true;
        }
        return testMethods.stream().allMatch(m -> tagged(m, group));
    }

    private static boolean tagged(AnnotatedElement element, String group) {
        return AnnotationSupport.findRepeatableAnnotations(element, Tag.class)
                                .stream()
                                .anyMatch(t -> group.equals(t.value()));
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
