/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.google.protobuf.ByteString;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.world.proto.Manifest;
import com.hellblazer.luciferase.lucien.world.proto.ManifestFile;
import com.hellblazer.luciferase.lucien.world.proto.Part;
import com.hellblazer.luciferase.lucien.world.proto.PredatorPreyRun;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The files of a saved world: what is written is read back, and anything less than a whole save is refused. */
class WorldSaveFilesTest {

    private static final UUID LEFT  = new UUID(1, 2);
    private static final UUID RIGHT = new UUID(-3, 4);

    @TempDir
    Path folder;

    private WorldSave world;

    @BeforeEach
    void aWorld() {
        var hunter = new EntityState(new Point3d(1.5, 0.1f, 200), new Vector3f(-0.0f, Float.MIN_VALUE, 3), EntityType.PREDATOR,
                                     147f, 12, new BehaviourMemory("prey", 1, 2, 3, 4, 0), EntityState.ContentKind.TYPE,
                                     "PREDATOR");
        var bare = new EntityState(new Point3d(), null, null, 0f, 0, null, null, null);
        var named = new EntityState(new Point3d(9, 9, 9), null, EntityType.PREY, 1f, 0, null, EntityState.ContentKind.STRING,
                                    "Zoë");
        world = new WorldSave(77, 50, PredatorPreyRun.newBuilder().setSeed(-5).setWorldSize(512).build(),
                              List.of(new WorldSave.Bubble(LEFT, new Tet(0, 0, 0, (byte) 12, (byte) 0).tmIndex(), 90, 0),
                                      new WorldSave.Bubble(RIGHT, new Tet(0, 0, 0, (byte) 12, (byte) 1).tmIndex(), 0, 100)),
                              List.of(new WorldSave.Entity("a", LEFT, hunter), new WorldSave.Entity("b", RIGHT, bare),
                                      new WorldSave.Entity("c", RIGHT, named)));
    }

    @Test
    void aWorldIsReadBackAsItWasWritten() throws IOException {
        WorldSaveFiles.write(folder, world);

        var read = WorldSaveFiles.read(folder);
        assertEquals(world, read);
        // Vector3f.equals takes the two zeros for one.
        assertEquals(Float.floatToRawIntBits(-0.0f),
                     Float.floatToRawIntBits(read.entities().get(0).state().velocity().x), "to the last bit");
    }

    @Test
    void equalWorldsGiveEqualFilesInWhateverOrderTheyAreListed() throws IOException {
        var bubbles = new java.util.ArrayList<>(world.bubbles());
        var entities = new java.util.ArrayList<>(world.entities());
        Collections.reverse(bubbles);
        Collections.reverse(entities);
        var one = folder.resolve("one");
        var other = folder.resolve("other");
        WorldSaveFiles.write(one, world);
        WorldSaveFiles.write(other, new WorldSave(77, 50, world.run(), bubbles, entities));

        for (var name : List.of(WorldSaveFiles.MANIFEST, WorldSaveFiles.partName(0))) {
            assertEquals(-1L, Files.mismatch(one.resolve(name), other.resolve(name)), name);
        }
    }

    @Test
    void aSaveIsNeverWrittenOver() throws IOException {
        WorldSaveFiles.write(folder, world);
        var before = Files.readAllBytes(folder.resolve(WorldSaveFiles.partName(0)));

        var later = new WorldSave(78, 50, world.run(), world.bubbles(), List.of());
        assertThrows(FileAlreadyExistsException.class, () -> WorldSaveFiles.write(folder, later));
        assertArrayEquals(before, Files.readAllBytes(folder.resolve(WorldSaveFiles.partName(0))));
        assertEquals(world, WorldSaveFiles.read(folder));
    }

    @Test
    void aSaveThatStoppedBeforeItsManifestIsNoSaveAndCanBeMadeAgain() throws IOException {
        WorldSaveFiles.write(folder, world);
        Files.move(folder.resolve(WorldSaveFiles.MANIFEST), folder.resolve(WorldSaveFiles.MANIFEST + ".tmp"));

        assertFalse(WorldSaveFiles.exists(folder));
        assertThrows(NoSuchFileException.class, () -> WorldSaveFiles.read(folder));

        var later = new WorldSave(78, 50, world.run(), world.bubbles(), List.of());
        WorldSaveFiles.write(folder, later);
        assertEquals(later, WorldSaveFiles.read(folder));
    }

    @Test
    void aChangedByteAnywhereIsFound() throws IOException {
        WorldSaveFiles.write(folder, world);
        for (var name : List.of(WorldSaveFiles.MANIFEST, WorldSaveFiles.partName(0))) {
            var file = folder.resolve(name);
            var whole = Files.readAllBytes(file);
            for (int i = 0; i < whole.length; i++) {
                var changed = whole.clone();
                changed[i] ^= 0x10;
                Files.write(file, changed);
                assertThrows(IOException.class, () -> WorldSaveFiles.read(folder), name + " byte " + i);
            }
            Files.write(file, java.util.Arrays.copyOf(whole, whole.length - 1));
            assertThrows(IOException.class, () -> WorldSaveFiles.read(folder), name + " cut short");
            Files.write(file, whole);
        }
        assertEquals(world, WorldSaveFiles.read(folder));
    }

    @Test
    void aMissingPartIsRefused() throws IOException {
        WorldSaveFiles.write(folder, world);
        Files.delete(folder.resolve(WorldSaveFiles.partName(0)));
        assertThrows(NoSuchFileException.class, () -> WorldSaveFiles.read(folder));
    }

    @Test
    void anotherFormatIsRefusedByItsNumberBeforeAnythingElseIsRead() throws IOException {
        WorldSaveFiles.write(folder, world);
        // The rest is not what this build would write, and is not looked at.
        Files.write(folder.resolve(WorldSaveFiles.MANIFEST),
                    ManifestFile.newBuilder().setFormat(2).setManifest(ByteString.copyFromUtf8("new")).build().toByteArray());

        var refused = assertThrows(IOException.class, () -> WorldSaveFiles.read(folder));
        assertTrue(refused.getMessage().contains("format 2") && refused.getMessage().contains("reads format 1"),
                   refused.getMessage());
    }

    @Test
    void aPartOfAnotherSaveOrWithOtherCountsIsRefusedThoughItsChecksumIsRight() throws IOException {
        WorldSaveFiles.write(folder, world);
        var part = Part.parseFrom(Files.readAllBytes(folder.resolve(WorldSaveFiles.partName(0))));

        replacePart(part.toBuilder().setTick(76).build());
        assertRefusedFor("of tick 76");
        replacePart(part.toBuilder().removeEntities(2).build());
        assertRefusedFor("2 entities");
        replacePart(part.toBuilder().setEntities(1, part.getEntities(0)).build());
        assertRefusedFor("entity a is in the world twice");
        replacePart(part.toBuilder().setEntities(0, part.getEntities(0).toBuilder().clearState()).build());
        assertRefusedFor("no state");
    }

    @Test
    void aWorldThatHoldsSomethingTwiceOrNowhereIsNotSaved() {
        var bubble = world.bubbles().get(0);
        var entity = world.entities().get(0);
        assertThrows(IllegalArgumentException.class,
                     () -> new WorldSave(1, 50, world.run(), List.of(bubble), List.of(entity, entity)));
        assertThrows(IllegalArgumentException.class,
                     () -> new WorldSave(1, 50, world.run(), List.of(bubble, bubble), List.of()));
        assertThrows(IllegalArgumentException.class,
                     () -> new WorldSave(1, 50, world.run(), List.of(world.bubbles().get(1)), List.of(entity)));
    }

    /** Puts {@code part} in the save with a manifest that has its checksum. */
    private void replacePart(Part part) throws IOException {
        var bytes = part.toByteArray();
        Files.write(folder.resolve(WorldSaveFiles.partName(0)), bytes);
        var file = ManifestFile.parseFrom(Files.readAllBytes(folder.resolve(WorldSaveFiles.MANIFEST)));
        var manifest = Manifest.parseFrom(file.getManifest()).toBuilder();
        manifest.getPartsBuilder(0).setSha256(WorldSaveFiles.sha256(bytes));
        var changed = manifest.build().toByteString();
        Files.write(folder.resolve(WorldSaveFiles.MANIFEST),
                    file.toBuilder().setManifest(changed).setSha256(WorldSaveFiles.sha256(changed.toByteArray())).build()
                        .toByteArray());
    }

    private void assertRefusedFor(String reason) {
        var refused = assertThrows(IOException.class, () -> WorldSaveFiles.read(folder));
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }
}
