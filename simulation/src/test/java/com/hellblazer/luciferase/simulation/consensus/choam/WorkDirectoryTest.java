/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That a test's work directory is removed after it, and what a failure to remove one says.
 *
 * @author hal.hildebrand
 */
class WorkDirectoryTest {

    /** The directory the annotation gave a test of this class, looked at again once that test's context has closed. */
    private static Path handedOut;

    @AfterAll
    static void theWorkDirectoryWasRemovedAfterItsTest() {
        if (handedOut != null) {
            assertFalse(Files.exists(handedOut), "left behind: " + handedOut);
        }
    }

    /** What the report says of the thread of this name: its line and the frames under it, or nothing. */
    private static String entry(String report, String name) {
        return Arrays.stream(report.split("\n  #"))
                     .filter(e -> e.contains("\"" + name + "\""))
                     .findFirst()
                     .orElse("");
    }

    /** The other half of this is {@link #theWorkDirectoryWasRemovedAfterItsTest}. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theWorkDirectoryIsThereForItsTest(@WorkDirectory Path dir) throws Exception {
        assertTrue(Files.isDirectory(dir), "not made: " + dir);
        Files.writeString(Files.createDirectory(dir.resolve("inside")).resolve("file.bin"), "x");
        handedOut = dir;
    }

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
        assertTrue(Utils.waitForCondition(10_000, 5, () -> writer.getState() == Thread.State.WAITING),
                   "the writer did not get to its wait: " + writer.getState());
        // a directory without the write permission keeps what it holds
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-x------"));
        try {
            var failure = assertThrows(IOException.class, () -> WorkDirectory.Resolver.delete(root)).getMessage();

            assertAll(() -> assertTrue(failure.contains("locked/left.bin, 3 bytes, modified "), failure),
                      () -> assertTrue(entry(failure, "late-writer").contains("CountDownLatch.await"), failure),
                      () -> assertFalse(Files.exists(removable), "what could be removed was"));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
            release.countDown();
            writer.join();
        }
    }
}
