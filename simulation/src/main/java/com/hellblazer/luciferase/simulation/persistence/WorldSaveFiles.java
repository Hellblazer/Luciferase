/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.google.protobuf.ByteString;
import com.hellblazer.luciferase.lucien.world.proto.Manifest;
import com.hellblazer.luciferase.lucien.world.proto.ManifestFile;
import com.hellblazer.luciferase.lucien.world.proto.Part;
import com.hellblazer.luciferase.lucien.world.proto.PartEntry;
import com.hellblazer.luciferase.lucien.world.proto.SavedBubble;
import com.hellblazer.luciferase.lucien.world.proto.SavedEntity;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;

/**
 * The files of a {@link WorldSave}, as {@code world.proto} describes them. A save is a folder of its own. Its manifest
 * is written last and under another name first, so a folder either holds a whole save or, to every reader, none.
 * Equal worlds give equal files.
 */
public final class WorldSaveFiles {

    /** The format this build writes, and the only one it reads. */
    public static final int FORMAT = 1;

    static final String MANIFEST = "world.pb";

    private WorldSaveFiles() {
    }

    /** True when {@code folder} holds a save, whole or damaged. */
    public static boolean exists(Path folder) {
        return Files.exists(folder.resolve(MANIFEST));
    }

    /**
     * Writes {@code save} into {@code folder}, which is made if need be.
     *
     * @throws FileAlreadyExistsException the folder holds a save already; it is left as it is
     */
    public static void write(Path folder, WorldSave save) throws IOException {
        if (exists(folder)) {
            throw new FileAlreadyExistsException(folder.toString(), null, "holds a saved world already");
        }
        Files.createDirectories(folder);

        var part = part(save).toByteArray();
        writeForced(folder.resolve(partName(0)), part);

        var manifest = Manifest.newBuilder()
                               .setTick(save.tick())
                               .setStepMillis(save.stepMillis())
                               .setPredatorPrey(save.run())
                               .addParts(PartEntry.newBuilder()
                                                  .setSha256(sha256(part))
                                                  .setBubbles(save.bubbles().size())
                                                  .setEntities(save.entities().size()))
                               .build()
                               .toByteString();
        var file = ManifestFile.newBuilder()
                               .setFormat(FORMAT)
                               .setManifest(manifest)
                               .setSha256(sha256(manifest.toByteArray()))
                               .build();
        var unfinished = folder.resolve(MANIFEST + ".tmp");
        writeForced(unfinished, file.toByteArray());
        Files.move(unfinished, folder.resolve(MANIFEST), StandardCopyOption.ATOMIC_MOVE);
        // The new names are on the disk only once the folders that hold them are.
        forceFolder(folder);
        forceFolder(folder.toAbsolutePath().getParent());
    }

    /**
     * Reads the save in {@code folder}, checking every part against the manifest first.
     *
     * @throws NoSuchFileException the folder holds no save, or a part is missing
     * @throws IOException         the save is damaged, or of a format this build does not read
     */
    public static WorldSave read(Path folder) throws IOException {
        if (!exists(folder)) {
            throw new NoSuchFileException(folder.toString(), null, "holds no saved world");
        }
        try {
            var file = ManifestFile.parseFrom(Files.readAllBytes(folder.resolve(MANIFEST)));
            if (file.getFormat() != FORMAT) {
                throw new IOException("the world saved in " + folder + " has format " + file.getFormat()
                                      + "; this build reads format " + FORMAT);
            }
            var bytes = file.getManifest().toByteArray();
            check(sha256(bytes).equals(file.getSha256()), folder, "the manifest's checksum is wrong");
            var manifest = Manifest.parseFrom(bytes);
            check(manifest.hasPredatorPrey(), folder, "the manifest names no kind of run");

            var bubbles = new ArrayList<WorldSave.Bubble>();
            var entities = new ArrayList<WorldSave.Entity>();
            for (int i = 0; i < manifest.getPartsCount(); i++) {
                readPart(folder, i, manifest, bubbles, entities);
            }
            return new WorldSave(manifest.getTick(), manifest.getStepMillis(), manifest.getPredatorPrey(), bubbles,
                                 entities);
        } catch (IllegalArgumentException e) {
            throw new IOException("the world saved in " + folder + " is damaged: " + e.getMessage(), e);
        }
    }

    private static void readPart(Path folder, int index, Manifest manifest, ArrayList<WorldSave.Bubble> bubbles,
                                 ArrayList<WorldSave.Entity> entities) throws IOException {
        var entry = manifest.getParts(index);
        var name = partName(index);
        var bytes = Files.readAllBytes(folder.resolve(name));
        check(sha256(bytes).equals(entry.getSha256()), folder, "the checksum of " + name + " is wrong");
        var part = Part.parseFrom(bytes);
        check(part.getTick() == manifest.getTick(), folder, name + " is of tick " + part.getTick()
                                                            + ", the manifest of tick " + manifest.getTick());
        check(part.getBubblesCount() == entry.getBubbles() && part.getEntitiesCount() == entry.getEntities(), folder,
              name + " holds " + part.getBubblesCount() + " bubbles and " + part.getEntitiesCount()
              + " entities, the manifest says " + entry.getBubbles() + " and " + entry.getEntities());
        for (var b : part.getBubblesList()) {
            check(b.hasId() && b.hasCell(), folder, "a bubble in " + name + " has no identifier or no cell");
            bubbles.add(new WorldSave.Bubble(OwnershipCodec.bubble(b.getId()), OwnershipCodec.cell(b.getCell()),
                                             b.getNoSplitBefore(), b.getNoCollapseBefore()));
        }
        for (var e : part.getEntitiesList()) {
            check(e.hasBubble() && e.hasState(), folder, "entity " + e.getId() + " has no bubble or no state");
            entities.add(new WorldSave.Entity(e.getId(), OwnershipCodec.bubble(e.getBubble()),
                                              OwnershipCodec.state(e.getState())));
        }
    }

    private static Part part(WorldSave save) {
        var part = Part.newBuilder().setTick(save.tick());
        save.bubbles().stream().sorted((a, b) -> a.cell().compareTo(b.cell())).forEach(
        b -> part.addBubbles(SavedBubble.newBuilder()
                                        .setId(OwnershipCodec.bubble(b.id()))
                                        .setCell(OwnershipCodec.cell(b.cell()))
                                        .setNoSplitBefore(b.noSplitBefore())
                                        .setNoCollapseBefore(b.noCollapseBefore())));
        save.entities().stream().sorted(Comparator.comparing(WorldSave.Entity::id)).forEach(
        e -> part.addEntities(SavedEntity.newBuilder()
                                         .setId(e.id())
                                         .setBubble(OwnershipCodec.bubble(e.bubble()))
                                         .setState(OwnershipCodec.state(e.state()))));
        return part.build();
    }

    static String partName(int index) {
        return "part-" + index + ".pb";
    }

    private static void check(boolean holds, Path folder, String otherwise) throws IOException {
        if (!holds) {
            throw new IOException("the world saved in " + folder + " is damaged: " + otherwise);
        }
    }

    private static void writeForced(Path file, byte[] bytes) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                                            StandardOpenOption.TRUNCATE_EXISTING)) {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void forceFolder(Path folder) throws IOException {
        // Windows opens no folder as a file, and needs none forced. A root has no parent.
        if (folder == null || System.getProperty("os.name", "").startsWith("Windows")) {
            return;
        }
        try (var channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    static ByteString sha256(byte[] bytes) {
        try {
            return ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
