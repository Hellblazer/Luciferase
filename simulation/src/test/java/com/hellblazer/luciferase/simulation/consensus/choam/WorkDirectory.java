/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.ExtensionContext.Store.CloseableResource;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;

/**
 * A directory for one test, removed after it, like JUnit's {@code @TempDir}. When it cannot be removed the failure says
 * what is left in it, with sizes and modification times, and which threads are alive, so that a writer that outlived its
 * test can be named.
 *
 * @author hal.hildebrand
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(WorkDirectory.Resolver.class)
@interface WorkDirectory {

    /** Makes the directory and removes it when the test's context closes. */
    final class Resolver implements ParameterResolver {

        @Override
        public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
            return parameter.isAnnotated(WorkDirectory.class) && parameter.getParameter().getType() == Path.class;
        }

        @Override
        public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
            try {
                var directory = Files.createTempDirectory("choam-");
                var test = context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod()
                                                                                        .getName();
                var begun = System.nanoTime();
                context.getStore(Namespace.create(WorkDirectory.class)).put(directory, (CloseableResource) () -> {
                    // the one record of a method's time in CI, where surefire prints only class times
                    LoggerFactory.getLogger(WorkDirectory.class)
                                 .info("{} {} took {} ms", test, context.getDisplayName(),
                                       (System.nanoTime() - begun) / 1_000_000);
                    delete(directory);
                });
                return directory;
            } catch (IOException e) {
                throw new IllegalStateException("Cannot make a work directory", e);
            }
        }

        /** Remove the tree. Every path that can be removed is; the exception describes the rest. */
        static void delete(Path root) throws IOException {
            var failures = new ArrayList<IOException>();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    remove(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    if (!(failure instanceof NoSuchFileException)) {
                        failures.add(failure);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) {
                    remove(directory);
                    return FileVisitResult.CONTINUE;
                }

                private void remove(Path path) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        failures.add(e);
                    }
                }
            });
            if (!failures.isEmpty()) {
                var report = new IOException(describe(root));
                failures.forEach(report::addSuppressed);
                throw report;
            }
        }

        private static String describe(Path root) {
            var report = new StringBuilder("Cannot remove the work directory ").append(root).append("\nLeft in it:");
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                        return left(directory, attributes);
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        return left(file, attributes);
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException failure) {
                        report.append("\n  ").append(root.relativize(file)).append(", unreadable: ").append(failure);
                        return FileVisitResult.CONTINUE;
                    }

                    private FileVisitResult left(Path path, BasicFileAttributes attributes) {
                        report.append("\n  ")
                              .append(path.equals(root) ? "." : root.relativize(path).toString())
                              .append(attributes.isDirectory() ? "/" : ", " + attributes.size() + " bytes")
                              .append(", modified ")
                              .append(attributes.lastModifiedTime());
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                report.append("\n  (cannot list: ").append(e).append(')');
            }
            report.append("\nLive threads:");
            for (var thread : ClusterThreads.all()) {
                report.append("\n  #").append(thread.id()).append(" \"").append(thread.name()).append('"');
                thread.stack().stream().limit(12).forEach(frame -> report.append("\n      ").append(frame));
            }
            return report.toString();
        }
    }
}
