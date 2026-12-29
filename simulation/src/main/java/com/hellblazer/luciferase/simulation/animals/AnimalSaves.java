/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.google.protobuf.ByteString;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.WorldCut;
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import com.hellblazer.luciferase.simulation.persistence.SaveRetention;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Writes a node's parts of the saves into {@code saves} in its directory, a folder for each save mark, on a thread of its
 * own: neither the log nor the animals wait for the disk. The parts of all nodes in one folder make a save
 * ({@link #complete}).
 * <p>
 * Its own old parts go after each save ({@link SaveRetention}).
 * <p>
 * Once the part of a last save is written, the file {@value #STOPPED} in the node's directory names its folder.
 */
final class AnimalSaves implements AutoCloseable {

    private static final Logger log     = LoggerFactory.getLogger(AnimalSaves.class);
    static final String         SAVES   = "saves";
    static final String         STOPPED = "stopped";

    private final Path                       directory;
    private final ByteString                 settings;
    private final BiConsumer<String, Object> notes;
    private final Clock                      clock;
    private final ExecutorService            writer = Executors.newSingleThreadExecutor(
    Thread.ofPlatform().name("saves").factory());

    /**
     * @param directory the node's
     * @param settings  of the world, the same on all nodes
     * @param notes     where to note what became of each part
     */
    AnimalSaves(Path directory, ByteString settings, BiConsumer<String, Object> notes, Clock clock) {
        this.directory = Objects.requireNonNull(directory, "directory");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.notes = Objects.requireNonNull(notes, "notes");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Has the part written. A disk that fails costs this save, and not the world that runs. */
    void write(SavePart part) {
        writer.execute(() -> {
            var now = clock.currentTimeMillis();
            try {
                var folder = ClusterSaveFiles.write(directory.resolve(SAVES), part, settings, now).getFileName().toString();
                if (part.last()) {
                    // whole at any moment for one who waits for it
                    var unfinished = Files.writeString(directory.resolve(STOPPED + ".new"), folder + "\n");
                    Files.move(unfinished, directory.resolve(STOPPED), StandardCopyOption.ATOMIC_MOVE);
                }
                notes.accept(part.last() ? "stopped" : "saved", folder);
            } catch (IOException | RuntimeException e) {
                log.error("No part of the save at {} in {}", part.height(), directory, e);
                notes.accept("notSaved", e);
                return;
            }
            clearOld(now);
        });
    }

    private void clearOld(long now) {
        try {
            SaveRetention.clearOwn(directory.resolve(SAVES), now);
        } catch (IOException | RuntimeException e) {
            log.warn("Old parts of saves stay in {}", directory, e);
        }
    }

    /** The world goes on after a last save. */
    void goesOn() {
        writer.execute(() -> {
            try {
                Files.deleteIfExists(directory.resolve(STOPPED));
            } catch (IOException e) {
                log.warn("{} still says that the world has stopped", directory.resolve(STOPPED), e);
            }
        });
    }

    /** Waits for what is still to be written, for some seconds. */
    @Override
    public void close() throws InterruptedException {
        writer.shutdown();
        if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
            log.error("A part of a save in {} is not written", directory);
        }
    }

    /**
     * What became of a mark's folder.
     *
     * @param save    whether it is a whole save that can be read
     * @param what what it holds, or what is wrong
     */
    record Found(boolean save, String what) {
    }

    /**
     * Makes saves of the marks' folders in which the parts are the whole world. Those that are saves already are read to
     * see that they are sound.
     *
     * @return each mark's folder by name, in the order of the log
     */
    static TreeMap<String, Found> complete(Path saves) throws IOException {
        var folders = new ArrayList<Path>();
        try (var files = Files.newDirectoryStream(saves, Files::isDirectory)) {
            files.forEach(folders::add);
        }
        var found = new TreeMap<String, Found>();
        for (var folder : folders) {
            found.put(folder.getFileName().toString(), completed(folder));
        }
        return found;
    }

    private static Found completed(Path folder) {
        try {
            var missing = ClusterSaveFiles.exists(folder) ? List.<WorldCut.Missing>of() : ClusterSaveFiles.complete(folder);
            if (!missing.isEmpty()) {
                return new Found(false, "without what these nodes have: "
                                        + missing.stream().map(WorldCut.Missing::node).distinct().toList());
            }
            var save = ClusterSaveFiles.read(folder);
            return new Found(true, save.entities().size() + " animals at tick " + save.tick());
        } catch (IOException e) {
            return new Found(false, e.toString());
        }
    }
}
