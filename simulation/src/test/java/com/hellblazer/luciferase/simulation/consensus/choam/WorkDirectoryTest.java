/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failure to remove a test's work directory says.
 *
 * @author hal.hildebrand
 */
class WorkDirectoryTest {

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aDirectoryThatCannotBeRemovedIsReportedWithWhatIsLeftAndTheLiveThreads(@TempDir Path dir) throws Exception {
        var root = Files.createDirectory(dir.resolve("work"));
        var removable = Files.writeString(root.resolve("removable.bin"), "x");
        var locked = Files.createDirectory(root.resolve("locked"));
        Files.writeString(locked.resolve("left.bin"), "abc");
        var release = new CountDownLatch(1);
        var writer = Thread.ofVirtual().name("late-writer").start(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        // a directory without the write permission keeps what it holds
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-x------"));
        try {
            var failure = assertThrows(IOException.class, () -> WorkDirectory.Resolver.delete(root)).getMessage();

            assertAll(() -> assertTrue(failure.contains("locked/left.bin, 3 bytes, modified "), failure),
                      () -> assertTrue(failure.contains("\"late-writer\""), failure),
                      () -> assertFalse(Files.exists(removable), "what could be removed was"));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
            release.countDown();
            writer.join();
        }
    }
}
