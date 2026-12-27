/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One file of measurement lines under {@code target/choam-measurements/}, written after every line so that a run that
 * dies leaves the ones before it. It counts the lines it is told to expect, one for each configuration and scene, so
 * that {@link #assertComplete} fails on a scene that did not run or returned without a line.
 *
 * @author hal.hildebrand
 */
final class MeasurementFile {

    /** A scene, giving the line that says what happened in it. */
    @FunctionalInterface
    interface Scene {
        String run() throws Exception;
    }

    private static final Logger log = LoggerFactory.getLogger(MeasurementFile.class);

    private final Path         file;
    private final List<String> lines  = new ArrayList<>();
    private final List<String> broken = new ArrayList<>();
    private       int          expected;

    MeasurementFile(String name) throws IOException {
        var directory = Path.of("target", "choam-measurements");
        Files.createDirectories(directory);
        this.file = directory.resolve(name);
        Files.deleteIfExists(file);
    }

    /** A line about the configuration, or a summary. */
    void note(String line) {
        expected++;
        write(line);
    }

    /**
     * Run a scene and write its line. What the cluster did in it is in the line; a scene that throws did not run, which
     * is written too and fails {@link #assertComplete}.
     *
     * @return whether it ran
     */
    boolean scene(String name, Scene scene) throws InterruptedException {
        expected++;
        try {
            write(name + ": " + scene.run());
            return true;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception | AssertionError e) {
            log.error("{} did not run", name, e);
            broken.add(name);
            write("%s: did not run: %s".formatted(name, String.valueOf(e).replaceAll("\\s+", " ")));
            return false;
        }
    }

    void assertComplete() {
        assertEquals(List.of(), broken, "scenes that did not run, see " + file);
        assertEquals(expected, lines.size(), "lines in " + file);
    }

    private void write(String line) {
        lines.add(line);
        log.info(line);
        try {
            Files.write(file, lines);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
