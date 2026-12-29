/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.world.proto.Manifest;
import com.hellblazer.luciferase.lucien.world.proto.NodePart;
import com.hellblazer.luciferase.lucien.world.proto.NodePartFile;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backup;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.consensus.ownership.UnknownBatchFormatException;
import com.hellblazer.luciferase.simulation.consensus.ownership.WorldCut;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The saves of a world on several nodes, as {@code world.proto} describes them (RDR-025, "Saving a world"). There is one
 * folder for the saves of one life of a cluster, from its empty log to its stop, and in it one for each save mark. The
 * nodes may share it, or each may have its own, and somebody brings the parts of a mark into one folder afterwards.
 * <p>
 * A mark's folder is a save only once {@link #complete} has found the parts to be the whole world and has put that beside
 * them, in the files of any saved world ({@link WorldSaveFiles}). Those do not depend on the format of the ownership log,
 * so a later build can go on from them.
 */
public final class ClusterSaveFiles {

    /** The format of the nodes' parts that this build writes, and the only one it reads. */
    public static final int FORMAT = 1;

    private static final Pattern MARK = Pattern.compile("\\d{19}-[0-9a-f]+-[0-9a-f]{16}-\\d+");

    private record Part(SavePart part, ByteString settings) {
    }

    private ClusterSaveFiles() {
    }

    /**
     * Writes a node's part into the folder of its mark.
     *
     * @param saves    the folder for the saves of this life of the cluster; it is made if need be
     * @param settings what the program that runs the world needs besides the entities, the same on all nodes
     * @param now      the time in milliseconds since 1970, by which old saves are cleared ({@link SaveRetention})
     * @return the folder of the mark
     */
    public static Path write(Path saves, SavePart part, ByteString settings, long now) throws IOException {
        var mark = part.mark();
        // by name in the order of the log
        var folder = saves.resolve("%019d-%s-%016x-%d".formatted(part.height(), name(mark.node()), mark.run(),
                                                                  mark.sequence()));
        Files.createDirectories(folder);
        var bytes = NodePart.newBuilder()
                            .setMarkNode(OwnershipCodec.member(mark.node()))
                            .setMarkRun(mark.run())
                            .setMarkSequence(mark.sequence())
                            .setLast(part.last())
                            .setTick(part.tick())
                            .setSettings(settings)
                            .setMaps(part.maps())
                            .setHeld(ByteString.copyFrom(OwnershipCodec.encodeMessage(part.held())))
                            .setWrittenAtMillis(now)
                            .build()
                            .toByteString();
        SafeFiles.replace(folder, partName(part.held().node()),
                          NodePartFile.newBuilder()
                                      .setFormat(FORMAT)
                                      .setPart(bytes)
                                      .setSha256(SafeFiles.sha256(bytes.toByteArray()))
                                      .build()
                                      .toByteArray());
        return folder;
    }

    /**
     * Makes the mark's folder a save, if the parts in it are the whole world.
     *
     * @return the parts of these nodes are still missing, or have not all that they should; empty if it is a save now
     * @throws IOException a part is damaged, or does not belong to the others
     */
    public static List<WorldCut.Missing> complete(Path folder) throws IOException {
        var parts = new TreeMap<String, Part>();
        try (var files = Files.newDirectoryStream(folder, "node-*.pb")) {
            for (var file : files) {
                parts.put(file.getFileName().toString(), readPart(file));
            }
        }
        if (parts.isEmpty()) {
            throw new NoSuchFileException(folder.toString(), null, "holds no part of a save");
        }
        var maps = maps(folder, parts.firstEntry().getValue());
        // One that is not asked for, and may come or not, does not count: all have to make the same manifest.
        var needed = WorldCut.writers(maps).stream().map(ClusterSaveFiles::partName).toList();
        parts.keySet().retainAll(needed);
        var cut = cut(folder, maps, List.copyOf(parts.values()));
        if (!cut.isComplete()) {
            return cut.incomplete();
        }
        if (parts.size() < needed.size()) {
            // The cut would do without it, but not everyone would find it missing.
            return WorldCut.writers(maps)
                           .stream()
                           .filter(node -> !parts.containsKey(partName(node)))
                           .map(node -> new WorldCut.Missing(null, null, node))
                           .toList();
        }
        var tick = parts.values().stream().mapToLong(p -> p.part().tick()).max().orElseThrow();
        var bubbles = maps.placement().entries().stream().map(e -> new WorldSave.Bubble(e.bubble(), e.cell(), 0, 0)).toList();
        var entities = new ArrayList<WorldSave.Entity>();
        cut.entities().forEach((id, saved) -> entities.add(new WorldSave.Entity(id, saved.region(), saved.state())));
        WorldSaveFiles.write(folder, Manifest.newBuilder()
                                             .setTick(tick)
                                             .setSettings(parts.firstEntry().getValue().settings()),
                             WorldSaveFiles.part(tick, bubbles, entities));
        return List.of();
    }

    /** True when the mark's folder holds a save, whole or damaged. */
    public static boolean exists(Path folder) {
        return WorldSaveFiles.exists(folder);
    }

    /** The newest save of this life of the cluster. The folders of marks that did not become a save are passed over. */
    public static Optional<Path> newest(Path saves) throws IOException {
        if (!Files.isDirectory(saves)) {
            return Optional.empty();
        }
        try (var folders = Files.list(saves)) {
            return folders.filter(ClusterSaveFiles::exists).max(Comparator.comparing(f -> f.getFileName().toString()));
        }
    }

    /**
     * Reads the save in a mark's folder. The nodes' parts are not read again.
     *
     * @throws NoSuchFileException the folder holds no save, or a file of it is missing
     * @throws IOException         the save is damaged, or of a format this build does not read
     */
    public static SavedWorld read(Path folder) throws IOException {
        var bubbles = new ArrayList<WorldSave.Bubble>();
        var entities = new ArrayList<WorldSave.Entity>();
        var read = WorldSaveFiles.read(folder, bubbles, entities);
        var manifest = read.manifest();
        check(manifest.hasSettings(), folder, "it is not that of a world on several nodes");
        var regions = new TreeMap<UUID, TetreeKey<?>>();
        for (var b : bubbles) {
            check(regions.put(b.id(), b.cell()) == null, folder, "a region twice");
        }
        var saved = new TreeMap<String, SavedWorld.Entity>();
        for (var e : entities) {
            check(saved.put(e.id(), new SavedWorld.Entity(e.bubble(), e.state())) == null, folder, "an entity twice");
        }
        try {
            return new SavedWorld(new Digest(DigestAlgorithm.SHA2_256, read.sha256().toByteArray()), manifest.getTick(),
                                  manifest.getSettings(), regions, saved);
        } catch (IllegalArgumentException e) {
            throw damaged(folder, e.getMessage(), e);
        }
    }

    /**
     * Copies the save, without the nodes' parts that it was made of, to a folder of its own.
     *
     * @throws java.nio.file.FileAlreadyExistsException there is a save already
     */
    public static void copy(Path folder, Path to) throws IOException {
        WorldSaveFiles.copy(folder, to);
    }

    /**
     * What a mark's parts say of when it was.
     *
     * @param atMillis since 1970, the middle one of the parts' times, for the case that a node's clock is wrong; 0 if none
     *                 says it
     * @param last     the world was stopped with it
     */
    record Written(long atMillis, boolean last) {
    }

    /** Also for parts of which this build cannot read the rest, and without those that are damaged. */
    static Written written(Path folder) throws IOException {
        var times = new ArrayList<Long>();
        boolean last = false;
        try (var files = Files.newDirectoryStream(folder, "node-*.pb")) {
            for (var path : files) {
                try {
                    var file = NodePartFile.parseFrom(Files.readAllBytes(path));
                    if (SafeFiles.sha256(file.getPart().toByteArray()).equals(file.getSha256())) {
                        var part = NodePart.parseFrom(file.getPart());
                        last |= part.getLast();
                        if (part.getWrittenAtMillis() > 0) {
                            times.add(part.getWrittenAtMillis());
                        }
                    }
                } catch (InvalidProtocolBufferException e) {
                    // damaged
                }
            }
        }
        times.sort(null);
        return new Written(times.isEmpty() ? 0 : times.get((times.size() - 1) / 2), last);
    }

    /** The folders of the marks, in the order of the log. */
    static List<Path> marks(Path saves) throws IOException {
        try (var folders = Files.list(saves)) {
            return folders.filter(f -> MARK.matcher(f.getFileName().toString()).matches() && Files.isDirectory(f))
                          .sorted(Comparator.comparing(f -> f.getFileName().toString()))
                          .toList();
        }
    }

    /** Deletes a mark's folder, but nothing in it that is not of a save: with that in it the folder stays. */
    static void delete(Path folder) throws IOException {
        // first what makes it a save, so that no half of one is taken for a save
        WorldSaveFiles.delete(folder);
        try (var files = Files.newDirectoryStream(folder, "node-*.pb*")) {
            for (var file : files) {
                Files.delete(file);
            }
        }
        Files.delete(folder);
    }

    private static OwnershipMaps maps(Path folder, Part part) throws IOException {
        try {
            return OwnershipMaps.restore(part.part().maps().toByteArray(), part.part().height());
        } catch (RuntimeException e) {
            throw damaged(folder, e.getMessage(), e);
        }
    }

    private static WorldCut cut(Path folder, OwnershipMaps maps, List<Part> parts) throws IOException {
        var first = parts.isEmpty() ? null : parts.getFirst();
        for (var part : parts) {
            check(part.part().mark().equals(first.part().mark()) && part.part().height() == first.part().height()
                  && part.part().last() == first.part().last() && part.part().maps().equals(first.part().maps())
                  && part.settings().equals(first.settings()), folder,
                  "the part of " + part.part().held().node() + " is of another save than that of "
                  + first.part().held().node());
        }
        return WorldCut.of(maps, parts.stream().map(p -> p.part().held()).toList());
    }

    private static Part readPart(Path path) throws IOException {
        var bytes = Files.readAllBytes(path);
        try {
            var file = NodePartFile.parseFrom(bytes);
            requireFormat(path, file.getFormat());
            check(SafeFiles.sha256(file.getPart().toByteArray()).equals(file.getSha256()), path, "its checksum is wrong");
            var part = NodePart.parseFrom(file.getPart());
            if (!(OwnershipCodec.decodeMessage(part.getHeld().toByteArray()) instanceof Backup held)) {
                throw damaged(path, "it has nothing of a node", null);
            }
            check(path.getFileName().toString().equals(partName(held.node())), path, "it is that of " + held.node());
            var mark = new BatchId(OwnershipCodec.member(part.getMarkNode()), part.getMarkRun(), part.getMarkSequence());
            return new Part(new SavePart(mark, part.getLast(), part.getTick(), part.getMaps(), held), part.getSettings());
        } catch (InvalidProtocolBufferException | IllegalArgumentException | UnknownBatchFormatException e) {
            throw damaged(path, e.getMessage(), e);
        }
    }

    private static void requireFormat(Path file, int format) throws IOException {
        if (format != FORMAT) {
            throw new IOException(file + " has format " + format + "; this build reads format " + FORMAT);
        }
    }

    private static void check(boolean holds, Path where, String otherwise) throws IOException {
        if (!holds) {
            throw damaged(where, otherwise, null);
        }
    }

    private static IOException damaged(Path where, String how, Exception cause) {
        return new IOException("the save in " + where + " is damaged: " + how, cause);
    }

    static String partName(Digest node) {
        return "node-" + name(node) + ".pb";
    }

    private static String name(Digest node) {
        var hex = new StringBuilder();
        for (byte b : node.getBytes()) {
            hex.append("%02x".formatted(b));
        }
        return hex.toString();
    }
}
