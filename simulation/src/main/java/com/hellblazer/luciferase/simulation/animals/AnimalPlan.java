/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.consensus.choam.ChoamSettings;
import com.hellblazer.luciferase.simulation.consensus.choam.DiskIdentity;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupPlan;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupPlan.Site;
import com.hellblazer.luciferase.simulation.consensus.choam.OwnershipNode;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * What every node of a world of {@link AnimalNodeMain}s has to be given alike, as a file of properties: who the nodes are,
 * where they are reached, and the settings. It holds no secret. Each node's keys are in a directory of its own.
 */
final class AnimalPlan {

    private static final String PLAN     = "plan.properties";
    private static final String PASSWORD = "identity.password";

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

    /** Makes a plan and the identities of its nodes, each in {@code node-<i>} of the directory. */
    static void prepare(Path directory, List<String> endpoints, Map<String, String> settings) throws IOException {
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
            case "prey", "scattered", "hunters", "lag" -> 0;
            case "lease" -> 1_000;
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

    int number(String setting) {
        return Integer.parseInt(values.getProperty(setting));
    }

    Duration time(String setting) {
        return Duration.ofMillis(number(setting));
    }

    long seed() {
        return Long.parseLong(values.getProperty("seed"));
    }

    List<Digest> members() {
        return sites.stream().map(Site::id).toList();
    }

    GroupPlan group() {
        var choam = ChoamSettings.standard()
                                 .withGossip(time("gossip"))
                                 .withBroadcast(time("broadcast"))
                                 .withBatch(time("batch"));
        return new GroupPlan(sites, choam, time("viewGossip"), DigestAlgorithm.DEFAULT.digest(values.getProperty("name")));
    }

    /** The times are to one another as in {@link LeaseTimes#DEFAULT}. */
    OwnershipNode.Recovery recovery() {
        var lease = time("lease");
        return new OwnershipNode.Recovery(
        new LeaseTimes(lease.dividedBy(10), lease, lease.dividedBy(10).multipliedBy(11), lease.dividedBy(20)),
        BackupTimes.DEFAULT);
    }
}
