/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backup;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupName;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionItems;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionMove;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionState;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.WorldCut;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The files of a world on several nodes. The world is two nodes with a region and an entity each. */
class ClusterSaveFilesTest {

    private static final Digest       A         = DigestAlgorithm.DEFAULT.digest("a");
    private static final Digest       B         = DigestAlgorithm.DEFAULT.digest("b");
    private static final Digest       STRANGER  = DigestAlgorithm.DEFAULT.digest("c");
    private static final UUID         REGION_A  = new UUID(1, 1), REGION_B = new UUID(1, 2);
    private static final TetreeKey<?> CELL_A    = new Tet(0, 0, 0, (byte) 5, (byte) 0).tmIndex();
    private static final TetreeKey<?> CELL_B    = new Tet(0, 0, 0, (byte) 5, (byte) 1).tmIndex();
    private static final ByteString   SETTINGS  = ByteString.copyFromUtf8("settings");

    @TempDir
    private Path saves;

    private static EntityState state(int at) {
        return new EntityState(new Point3d(at, 2, 3), new Vector3f(1, 0, 0), EntityType.PREY, 7, 11, null, null, null);
    }

    /** The maps when both nodes have opened, and more batches have followed. */
    private static OwnershipMaps maps(int more) {
        var maps = new OwnershipMaps();
        var seed = List.of(new PlacementEntry(REGION_A, CELL_A, A), new PlacementEntry(REGION_B, CELL_B, B));
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, 1, 0), false, seed, null, 0, List.of(), List.of(), 0), 1);
        maps.apply(new Batch(Batch.FORMAT, new BatchId(B, 1, 0), false, List.of(), null, 0, List.of(), List.of(), 0),
                   2);
        for (int i = 0; i < more; i++) {
            maps.apply(new Batch(Batch.FORMAT, new BatchId(A, 1, i + 1), false, List.of(), null, 0, List.of(),
                                 List.of(), 0), i + 3);
        }
        return maps;
    }

    private static SavePart part(Digest node, int more, long tick) {
        var maps = maps(more);
        var region = node.equals(A) ? REGION_A : REGION_B;
        var regions = node.equals(STRANGER) ? List.<RegionState>of() : List.of(new RegionState(region, 1, List.of(
        new RegionState.Resident("in " + region, 0, state(node.equals(A) ? 1 : 2), false))));
        return new SavePart(new BatchId(A, 1, more), true, tick, ByteString.copyFrom(maps.checkpoint()),
                            new Backup(node, 1, new BackupName(tick, maps.height()), regions, List.of(), List.of()));
    }

    private Path write(SavePart part) throws IOException {
        return ClusterSaveFiles.write(saves, part, SETTINGS, 1);
    }

    private Path whole(int more) throws IOException {
        write(part(A, more, 5));
        var folder = write(part(B, more, 9));
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
        return folder;
    }

    @Test
    void theWorldComesBackAsItWas() throws IOException {
        var save = ClusterSaveFiles.read(whole(1));
        assertEquals(9, save.tick());
        assertEquals(SETTINGS, save.settings());
        assertEquals(Map.of(REGION_A, CELL_A, REGION_B, CELL_B), save.regions());
        assertEquals(state(1), save.entities().get("in " + REGION_A).state());
        assertEquals(REGION_B, save.entities().get("in " + REGION_B).region());
        assertEquals(2, save.entities().size());
    }

    @Test
    void itIsNoSaveUntilEveryPartIsThere() throws IOException {
        var folder = write(part(A, 1, 5));
        assertEquals(List.of(B), ClusterSaveFiles.complete(folder).stream().map(WorldCut.Missing::node).distinct().toList());
        assertFalse(ClusterSaveFiles.exists(folder));
        assertEquals(Optional.empty(), ClusterSaveFiles.newest(saves));
        assertThrows(NoSuchFileException.class, () -> ClusterSaveFiles.read(folder));

        write(part(B, 1, 9));
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
        assertTrue(ClusterSaveFiles.exists(folder));
    }

    @Test
    void whoeverCompletesItMakesTheSameSave() throws IOException {
        var folder = whole(1);
        var id = ClusterSaveFiles.read(folder).id();
        // from a node that hosts nothing: whether it is there in time makes no difference
        write(part(STRANGER, 1, 77));
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
        assertEquals(id, ClusterSaveFiles.read(folder).id());
        write(part(A, 2, 5));
        var other = write(part(B, 2, 10));
        assertEquals(List.of(), ClusterSaveFiles.complete(other));
        assertNotEquals(id, ClusterSaveFiles.read(other).id());
    }

    /** B hosts both regions and has them; the log still waits for what A sent, so whether A's part comes is chance. */
    @Test
    void aPartThatWouldNotBeNeededIsWaitedForAllTheSame() throws IOException {
        var maps = maps(0);
        var gives = new RegionItems(null, List.of(),
                                    new RegionMove(B, List.of(new RegionMove.Given(REGION_A, 1)), List.of()), List.of());
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, 1, 1), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(), gives, 0), 3);
        assertEquals(B, maps.placement().get(REGION_A).orElseThrow().node(), "precondition");
        var has = List.of(new RegionState(REGION_A, 2, List.of()), new RegionState(REGION_B, 1, List.of()));
        var mark = new BatchId(A, 1, 1);
        var checkpoint = ByteString.copyFrom(maps.checkpoint());
        var name = new BackupName(5, 3);
        var folder = write(new SavePart(mark, true, 5, checkpoint, new Backup(B, 1, name, has, List.of(), List.of())));

        assertEquals(List.of(A), ClusterSaveFiles.complete(folder).stream().map(WorldCut.Missing::node).toList());
        write(new SavePart(mark, true, 5, checkpoint, new Backup(A, 1, name, List.of(), List.of(), List.of())));
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
    }

    @Test
    void theNewestIsTheOneHighestInTheLogThatIsWhole() throws IOException {
        assertEquals(Optional.empty(), ClusterSaveFiles.newest(saves.resolve("none")));
        var newest = whole(12);
        whole(3);
        write(part(A, 20, 5));
        assertEquals(Optional.of(newest), ClusterSaveFiles.newest(saves));
    }

    @Test
    void aChangedByteInAnyFileIsFound() throws IOException {
        var folder = whole(1);
        try (var files = Files.list(folder)) {
            for (var file : files.toList()) {
                var good = Files.readAllBytes(file);
                boolean ofANode = file.getFileName().toString().startsWith("node-");
                for (int i = 0; i < good.length; i++) {
                    var bad = good.clone();
                    bad[i] ^= 1;
                    Files.write(file, bad);
                    assertThrows(IOException.class, () -> {
                        if (ofANode) {
                            ClusterSaveFiles.complete(folder);
                        } else {
                            ClusterSaveFiles.read(folder);
                        }
                    }, () -> file + " with another byte");
                }
                Files.write(file, good);
            }
        }
        assertEquals(2, ClusterSaveFiles.read(folder).entities().size());
    }

    @Test
    void aPartOfAnotherSaveIsRefused() throws IOException {
        var folder = write(part(A, 1, 5));
        var other = write(part(B, 2, 9));
        var name = ClusterSaveFiles.partName(B);
        Files.copy(other.resolve(name), folder.resolve(name));
        assertThrows(IOException.class, () -> ClusterSaveFiles.complete(folder));

        Files.delete(folder.resolve(name));
        ClusterSaveFiles.write(saves, part(B, 1, 9), ByteString.copyFromUtf8("other settings"), 1);
        assertThrows(IOException.class, () -> ClusterSaveFiles.complete(folder));

        Files.copy(folder.resolve(ClusterSaveFiles.partName(A)), folder.resolve(ClusterSaveFiles.partName(STRANGER)));
        assertThrows(IOException.class, () -> ClusterSaveFiles.complete(folder), "a part under another's name");
    }

    @Test
    void aSaveOfAnotherKindOfWorldIsNotTakenForOne() throws IOException {
        var folder = whole(1);
        assertThrows(IOException.class, () -> WorldSaveFiles.read(folder));
    }
}
