/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.common.time.Clock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Generates a throwaway JKS keystore (self-signed RSA key and certificate) for TLS tests.
 * <p>
 * The JDK has no public API for building an X.509 certificate, so this runs the JDK's own
 * {@code keytool} in a child process. That adds no dependency. Each call produces a new key
 * pair under a random password; nothing is checked in.
 *
 * @author hal.hildebrand
 */
final class TestTlsKeystore {

    /** Validity of the generated certificate, in days. */
    static final int VALIDITY_DAYS = 30;

    private static final DateTimeFormatter KEYTOOL_DATE =
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final long TIMEOUT_SECONDS = 60;

    private final Path   path;
    private final String password;

    private TestTlsKeystore(Path path, String password) {
        this.path = path;
        this.password = password;
    }

    /**
     * Create {@code keystore.jks} in {@code dir}. The certificate is valid from one hour before
     * {@code clock} now, for {@link #VALIDITY_DAYS} days.
     */
    static TestTlsKeystore generate(Path dir, Clock clock) throws IOException, InterruptedException {
        var password = randomPassword();
        var file = dir.resolve("keystore.jks");
        var start = Instant.ofEpochMilli(clock.currentTimeMillis()).minusSeconds(3600);

        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        // keytool reads -startdate in its JVM's default zone; pin it to UTC to match KEYTOOL_DATE.
        var command = List.of(keytool, "-J-Duser.timezone=UTC", "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
                              "-sigalg", "SHA256withRSA", "-dname", "CN=localhost",
                              "-ext", "san=dns:localhost,ip:127.0.0.1",
                              "-startdate", KEYTOOL_DATE.format(start), "-validity", String.valueOf(VALIDITY_DAYS),
                              "-storetype", "JKS", "-keystore", file.toString(),
                              "-storepass:env", "TEST_TLS_STOREPASS", "-keypass:env", "TEST_TLS_STOREPASS");
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("TEST_TLS_STOREPASS", password);
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes());
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("keytool did not finish within " + TIMEOUT_SECONDS + "s");
        }
        if (process.exitValue() != 0 || !Files.exists(file)) {
            // keytool output holds no secret: the password travels in the environment, not on its command line.
            throw new IOException("keytool failed with exit " + process.exitValue() + ": " + output);
        }
        return new TestTlsKeystore(file, password);
    }

    /** A fresh random password, for tests that need one without a keystore behind it. */
    static String randomPassword() {
        var raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }

    Path path() {
        return path;
    }

    /** Doubles as the key password. */
    String password() {
        return password;
    }
}
