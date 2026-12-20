/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.common.testing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A throwaway EC key pair and self-signed certificate for mTLS tests, generated when first asked for.
 * <p>
 * The JDK has no public API for building an X.509 certificate, so this runs the JDK's own {@code keytool} in a
 * child process and reads the result back through {@link KeyStore}. Nothing is checked in: no key material
 * lives in the source tree. The key pair is made once per JVM and shared by every caller; it is random per run,
 * and the keystore it came from is deleted before this returns.
 * <p>
 * One copy, in the {@code common} test-jar. The class has no nested classes on purpose: the test-jar packages
 * only the class files its pom names.
 */
public final class TestCredentials {

    private static final long   TIMEOUT_SECONDS  = 60;
    private static final String PASSWORD_VARIABLE = "TEST_CREDENTIALS_STOREPASS";

    private static PrivateKey      key;
    private static X509Certificate certificate;

    private TestCredentials() {
    }

    /** The private key of {@link #certificate()}: EC, P-256. */
    public static synchronized PrivateKey privateKey() {
        generateOnce();
        return key;
    }

    /**
     * The self-signed certificate, {@code CN=luciferase-test}, valid from one hour ago for 30 days, signed with
     * {@code SHA256withECDSA}.
     */
    public static synchronized X509Certificate certificate() {
        generateOnce();
        return certificate;
    }

    private static void generateOnce() {
        if (key != null) {
            return;
        }
        try {
            var entry = generate(Path.of(System.getProperty("java.io.tmpdir")));
            certificate = (X509Certificate) entry.getCertificate();
            key = entry.getPrivateKey();
        } catch (IOException | java.security.GeneralSecurityException e) {
            throw new IllegalStateException("could not generate test credentials", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while generating test credentials", e);
        }
    }

    /**
     * Generates a key pair and certificate with {@code keytool} in a fresh directory under {@code parent}, reads
     * them into memory and deletes that directory before returning, whether or not the generation succeeded.
     * Package-private so a test can point {@code parent} at a temporary directory and check that nothing is left.
     */
    static KeyStore.PrivateKeyEntry generate(Path parent)
    throws IOException, InterruptedException, java.security.GeneralSecurityException {
        Path dir = Files.createTempDirectory(parent, "test-credentials");
        try {
            var store = dir.resolve("keystore.p12");
            var output = dir.resolve("keytool.out");
            var raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            var password = HexFormat.of().formatHex(raw);

            var process = keytoolProcess(store, output, password).start();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                throw new IOException("keytool did not finish within " + TIMEOUT_SECONDS + " s: " + read(output));
            }
            if (process.exitValue() != 0) {
                throw new IOException("keytool failed with exit " + process.exitValue() + ": " + read(output));
            }

            var keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keyStore.load(in, password.toCharArray());
            }
            return (KeyStore.PrivateKeyEntry) keyStore.getEntry("test", new KeyStore.PasswordProtection(
            password.toCharArray()));
        } finally {
            try (var files = Files.walk(dir)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException ignored) {
                // a leftover temp directory holds nothing secret: the keystore password is gone with this JVM
            }
        }
    }

    /**
     * The keytool process, not yet started. The password goes through the environment, never the command line.
     * {@code -startdate} is relative to now so a clock-skewed handshake does not see a certificate that is not yet
     * valid. Package-private so a test can inspect the argument list.
     */
    static ProcessBuilder keytoolProcess(Path store, Path output, String password) {
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var command = List.of(keytool, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1",
                              "-sigalg", "SHA256withECDSA", "-dname", "CN=luciferase-test", "-startdate", "-1H",
                              "-validity", "30", "-storetype", "PKCS12", "-keystore", store.toString(),
                              "-storepass:env", PASSWORD_VARIABLE);
        var builder = new ProcessBuilder(command).redirectErrorStream(true)
                                                 .redirectOutput(output.toFile())
                                                 .redirectInput(ProcessBuilder.Redirect.from(new java.io.File(
                                                 System.getProperty("os.name").startsWith("Windows") ? "NUL"
                                                                                                     : "/dev/null")));
        builder.environment().put(PASSWORD_VARIABLE, password);
        return builder;
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }
}
