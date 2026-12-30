/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.world.proto.Manifest;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backup;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupName;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.persistence.SaveRetention.OfMark;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SaveRetentionTest {

    private static final long   START  = Instant.parse("2026-12-29T12:00:00Z").toEpochMilli();
    private static final long   HOUR   = Duration.ofHours(1).toMillis();
    private static final Digest NODE   = DigestAlgorithm.DEFAULT.digest("a");
    private static final Digest OTHER  = DigestAlgorithm.DEFAULT.digest("b");
    private static final Digest THIRD  = DigestAlgorithm.DEFAULT.digest("c");

    @TempDir
    private Path saves;

    private static OfMark save(int hour) {
        return new OfMark("%05d".formatted(hour), START + hour * HOUR, false, true);
    }

    private static Path write(Path saves, Digest node, int mark, boolean last, long at) throws IOException {
        var part = new SavePart(new BatchId(NODE, 1, mark), last, mark, ByteString.copyFrom(new OwnershipMaps().checkpoint()),
                                new Backup(node, 1, new BackupName(1, mark), List.of(), List.of(), List.of()));
        return ClusterSaveFiles.write(saves, part, ByteString.EMPTY, at);
    }

    @Test
    void aWorldThatRunsKeepsADayOfSavesAndOneOfEachDayForAMonth() {
        var marks = new ArrayList<OfMark>();
        for (int hour = 0; hour <= 40 * 24; hour++) {
            marks.add(hour == 100 ? new OfMark("stop", START + hour * HOUR, true, true) : save(hour));
            var outdated = SaveRetention.outdated(marks);
            marks.removeIf(mark -> outdated.contains(mark.name()));
        }
        // the newest is of noon on day 40: 25 of the last 24 hours, and midnight of each day from 11 to 39, where the
        // last one is among the 25
        var hours = marks.stream().filter(m -> !m.last()).map(m -> (m.writtenAt() - START) / HOUR).toList();
        assertEquals(25 + 29, hours.size());
        assertTrue(hours.stream().filter(h -> h < 39 * 24).allMatch(h -> (h + 12) % 24 == 0), hours::toString);
        assertEquals("stop", marks.getFirst().name(), "one that the world was stopped with stays for good");
    }

    @Test
    void whatIsNoSaveGoesOnlyWhenThereIsANewerSave() {
        var parts = new OfMark("parts", START, false, false);
        var stopped = new OfMark("stopped", START, true, false);
        var unknown = new OfMark("unknown", 0, false, true);
        assertEquals(Set.of(), SaveRetention.outdated(List.of(parts, stopped, unknown)));
        assertEquals(Set.of(), SaveRetention.outdated(List.of(parts, stopped, unknown, save(24))));
        assertEquals(Set.of("parts"), SaveRetention.outdated(List.of(parts, stopped, unknown, save(25))));
    }

    @Test
    void aClockFarAheadDoesNotTakeTheNewestSaves() {
        var marks = new ArrayList<OfMark>();
        for (int hour = 0; hour < 20; hour++) {
            marks.add(save(hour));
        }
        marks.add(save(100_000));
        var outdated = SaveRetention.outdated(marks);
        assertFalse(outdated.contains(save(19).name()));
        assertEquals(marks.size() - SaveRetention.AT_LEAST, outdated.size());
    }

    @Test
    void theFoldersOfOldMarksAreDeleted() throws IOException {
        var old = write(saves, NODE, 1, false, START);
        write(saves, OTHER, 1, false, START + 1);
        Files.writeString(saves.resolve("notes.txt"), "not a save");
        Files.createDirectories(saves.resolve("mine"));
        var stop = write(saves, NODE, 2, true, START);
        var newest = write(saves, NODE, 3, false, START + 25 * HOUR);
        assertEquals(List.of(), SaveRetention.clear(saves), "there is no save yet");

        WorldSaveFiles.write(newest, Manifest.newBuilder(),
                             WorldSaveFiles.part(0, List.of(), List.of()));
        assertEquals(List.of(old.getFileName().toString()), SaveRetention.clear(saves));
        assertFalse(Files.exists(old));
        for (var kept : List.of(stop, newest, saves.resolve("mine"), saves.resolve("notes.txt"))) {
            assertTrue(Files.exists(kept), kept::toString);
        }
    }

    @Test
    void oneWrongClockAmongTheNodesDoesNotCount() throws IOException {
        write(saves, NODE, 1, false, START + 100_000 * HOUR);
        write(saves, OTHER, 1, false, START);
        var folder = write(saves, THIRD, 1, false, START + 1);
        assertEquals(START + 1, ClusterSaveFiles.written(folder).atMillis());
    }
}
