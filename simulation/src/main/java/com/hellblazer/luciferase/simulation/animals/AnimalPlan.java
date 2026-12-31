/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.world.proto.PredatorPreyRun;
import com.hellblazer.luciferase.simulation.consensus.choam.ChoamSettings;
import com.hellblazer.luciferase.simulation.consensus.choam.DiskIdentity;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupPlan;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupPlan.Site;
import com.hellblazer.luciferase.simulation.consensus.choam.OwnershipNode;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SaveTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/**
 * What every node of a world of {@link AnimalNodeMain}s has to be given alike, as a file of properties: who the nodes are,
 * where they are reached, and the settings. It holds no secret. Each node's keys are in a directory of its own.
 */
final class AnimalPlan {

    private static final String PLAN     = "plan.properties";
    private static final String PASSWORD = "identity.password";
    /** The directory of the save that the world begins from, and the setting that says which one it is. */
    static final String         SAVE     = "save";
    private static final int    GROUPS   = 12;
    /** Those that a save has. */
    private static final Set<String> OF_THE_WORLD = Set.of("seed", "prey", "scattered", "hunters");

    /** The settings and what they are if nothing is said. Times are in milliseconds. */
    private static final Map<String, String> SETTINGS = Map.ofEntries(
    Map.entry("seed", "42"), // of the animals
    Map.entry("prey", "120"), // in each of the 12 groups
    Map.entry("scattered", "524"), // prey in no group
    Map.entry("hunters", "36"),
    Map.entry("lag", "2"), // the ticks that a message between two nodes is expected to take at most
    Map.entry("patience", "20"), // the ticks after which a node that says nothing is left out of account
    Map.entry("lease", "20000"), // how long a node runs its animals without the log having heard it
    Map.entry("viewGossip", "50"), // between two rounds of Fireflies
    Map.entry("gossip", "250"), // between two rounds of the producers of the log, which only repair
    Map.entry("broadcast", "100"), // between two rounds in which blocks are passed on
    Map.entry("batch", "60"),
    Map.entry("slowestPace", "0"), // how long a producer of the log with nothing to order rests; 0 for not at all
    Map.entry("saves", "300000"), // between two saves of the running world
    Map.entry("timeout", "5000")); // after which something is given to the log again

    private final Properties values;
    private final List<Site> sites;

    private AnimalPlan(Properties values) {
        this.values = values;
        var read = new ArrayList<Site>();
        for (int i = 0; values.containsKey("node." + i); i++) {
            read.add(new Site(values.getProperty("node." + i),
                              Base64.getDecoder().decode(values.getProperty("inception." + i))));
        }
        sites = List.copyOf(read);
    }

    /**
     * Makes a plan and the identities of its nodes, each in {@code node-<i>} of the directory.
     *
     * @param from the folder of a save that the world is to begin from, which is copied to {@value #SAVE} in the directory;
     *             null for a new world
     */
    static void prepare(Path directory, List<String> endpoints, Map<String, String> settings, Path from) throws IOException {
        if (Files.exists(directory.resolve(PLAN))) {
            throw new IllegalStateException("There is a plan in " + directory);
        }
        if (endpoints.size() < 5 || endpoints.stream().distinct().count() < endpoints.size()) {
            throw new IllegalArgumentException("At least five nodes, at different endpoints: " + endpoints);
        }
        var values = new Properties();
        values.putAll(SETTINGS);
        for (var setting : settings.entrySet()) {
            if (!SETTINGS.containsKey(setting.getKey())) {
                throw new IllegalArgumentException("No setting " + setting.getKey() + ", but " + SETTINGS.keySet());
            }
            values.setProperty(setting.getKey(), Long.toString(checked(setting.getKey(), Long.parseLong(setting.getValue()))));
        }
        if (from != null) {
            var given = settings.keySet().stream().filter(OF_THE_WORLD::contains).sorted().toList();
            if (!given.isEmpty()) {
                throw new IllegalArgumentException("A world that begins from a save has its own " + given);
            }
            var save = ClusterSaveFiles.read(from);
            var config = config(save, from);
            values.setProperty("seed", Long.toString(config.seed()));
            values.setProperty("prey", Integer.toString(config.preyPerGroup()));
            values.setProperty("scattered", Integer.toString(config.scatteredPrey()));
            values.setProperty("hunters", Integer.toString(config.predators()));
            values.setProperty(SAVE, name(save));
            ClusterSaveFiles.copy(from, directory.resolve(SAVE));
        }
        values.setProperty("name", UUID.randomUUID().toString());
        var entropy = new SecureRandom();
        for (int i = 0; i < endpoints.size(); i++) {
            var node = Files.createDirectories(node(directory, i));
            var password = new byte[24];
            entropy.nextBytes(password);
            var file = node.resolve(PASSWORD);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, Base64.getEncoder().encodeToString(password));
            try (var identity = DiskIdentity.create(node.resolve("identity"), entropy, () -> password(directory, node))) {
                var event = identity.kerl().getKeyEvent(identity.member().getIdentifier().getCoordinates());
                values.setProperty("node." + i, endpoints.get(i));
                values.setProperty("inception." + i,
                                   Base64.getEncoder().encodeToString(event.toKeyEvent_().toByteArray()));
            }
        }
        try (var out = Files.newBufferedWriter(directory.resolve(PLAN))) {
            values.store(out, null);
        }
    }

    private static long checked(String setting, long value) {
        long least = switch (setting) {
            case "seed" -> Long.MIN_VALUE;
            case "prey", "scattered", "hunters", "lag", "slowestPace" -> 0;
            case "lease", "saves" -> 1_000;
            default -> 1;
        };
        if (value < least || !setting.equals("seed") && value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(setting + "=" + value + " is not from " + least + " to " + Integer.MAX_VALUE);
        }
        return value;
    }

    static AnimalPlan read(Path directory) throws IOException {
        var values = new Properties();
        try (var in = Files.newBufferedReader(directory.resolve(PLAN))) {
            values.load(in);
        }
        return new AnimalPlan(values);
    }

    static Path node(Path directory, int index) {
        return directory.resolve("node-" + index);
    }

    /** The keys of a node, which are encrypted with a password beside them: who can read the directory has them. */
    static DiskIdentity identity(Path directory, int index) {
        var node = node(directory, index);
        return DiskIdentity.load(node.resolve("identity"), new SecureRandom(), () -> password(directory, node));
    }

    private static char[] password(Path directory, Path node) {
        try {
            return Files.readString(node.resolve(PASSWORD)).toCharArray();
        } catch (IOException e) {
            throw new UncheckedIOException("No password for the keys of " + node + " in " + directory, e);
        }
    }

    /** The save that the world begins from; empty if it is a new one. */
    Optional<SavedWorld> save(Path directory) throws IOException {
        var id = values.getProperty(SAVE);
        if (id == null) {
            return Optional.empty();
        }
        var save = ClusterSaveFiles.read(directory.resolve(SAVE));
        if (!name(save).equals(id)) {
            throw new IOException(directory.resolve(SAVE) + " is not the save that this world was prepared from");
        }
        return Optional.of(save);
    }

    /** What the animals live by: that of the save, or for a new world the demo's with the plan's numbers. */
    Config config(Optional<SavedWorld> save, Path directory) throws IOException {
        if (save.isPresent()) {
            return config(save.get(), directory);
        }
        var demo = Config.defaults();
        return new Config(Long.parseLong(value("seed")), demo.worldSize(), GROUPS, number("prey"), demo.groupSpread(),
                          number("scattered"), number("hunters"), demo.splitThreshold(), demo.collapseThreshold(),
                          demo.topologyCheckInterval(), demo.minAgeTicks(), demo.maxRefinementLevels());
    }

    private static String name(SavedWorld save) {
        return HexFormat.of().formatHex(save.id().getBytes());
    }

    private static Config config(SavedWorld save, Path where) throws IOException {
        try {
            return PredatorPreyGridSimulation.configOf(PredatorPreyRun.parseFrom(save.settings()));
        } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
            throw new IOException("The save in " + where + " is not one of animals that this build can run: " + e.getMessage(), e);
        }
    }

    /** A plan of an older build doesn't have them all. */
    private String value(String setting) {
        return values.getProperty(setting, SETTINGS.get(setting));
    }

    int number(String setting) {
        return Integer.parseInt(value(setting));
    }

    Duration time(String setting) {
        return Duration.ofMillis(number(setting));
    }

    List<Digest> members() {
        return sites.stream().map(Site::id).toList();
    }

    GroupPlan group() {
        var choam = ChoamSettings.standard()
                                 .withGossip(time("gossip"))
                                 .withBroadcast(time("broadcast"))
                                 .withBatch(time("batch"))
                                 .withSlowestPace(time("slowestPace"));
        return new GroupPlan(sites, choam, time("viewGossip"), DigestAlgorithm.DEFAULT.digest(values.getProperty("name")));
    }

    SaveTimes saves() {
        return new SaveTimes(time("saves"), SaveTimes.DEFAULT.grace());
    }

    /** The times are to one another as in {@link LeaseTimes#DEFAULT}. */
    OwnershipNode.Recovery recovery() {
        var lease = time("lease");
        return new OwnershipNode.Recovery(
        new LeaseTimes(lease.dividedBy(10), lease, lease.dividedBy(10).multipliedBy(11), lease.dividedBy(20)),
        BackupTimes.DEFAULT);
    }
}
