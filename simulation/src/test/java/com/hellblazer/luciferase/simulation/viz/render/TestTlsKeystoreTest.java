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
import com.hellblazer.luciferase.simulation.distributed.integration.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards the generated TLS test keystore: it must load, hold a key, be valid now and stay valid
 * for at least {@link #MIN_REMAINING_DAYS} days, and differ on each run. The previous checked-in
 * keystore expired on a fixed date and broke the TLS tests; a generated one cannot.
 *
 * @author hal.hildebrand
 */
class TestTlsKeystoreTest {

    private static final long MIN_REMAINING_DAYS = 14;

    @TempDir
    Path dir;

    @Test
    void generatedCertificateIsValidNowAndNotNearExpiry() throws Exception {
        var clock = Clock.system();
        var cert = certificate(TestTlsKeystore.generate(dir, clock));

        assertDoesNotThrow(() -> cert.checkValidity(), "certificate must be valid right now");
        long remaining = cert.getNotAfter().getTime() - clock.currentTimeMillis();
        assertTrue(remaining > TimeUnit.DAYS.toMillis(MIN_REMAINING_DAYS),
                   "certificate expires in " + TimeUnit.MILLISECONDS.toDays(remaining) + " days");
    }

    @Test
    void certificateWindowFollowsInjectedClock() throws Exception {
        var clock = Clock.system();
        var fixed = new TestClock();
        fixed.setTime(clock.currentTimeMillis() + TimeUnit.DAYS.toMillis(400));
        var cert = certificate(TestTlsKeystore.generate(dir, fixed));

        // Valid at the injected time, not at the real one.
        assertDoesNotThrow(() -> cert.checkValidity(new java.util.Date(fixed.currentTimeMillis())));
        assertThrows(java.security.cert.CertificateNotYetValidException.class, cert::checkValidity);
    }

    @Test
    void keystoreHoldsPrivateKeyAndPasswordIsRandomPerRun() throws Exception {
        var first = TestTlsKeystore.generate(Files.createDirectory(dir.resolve("a")), Clock.system());
        var second = TestTlsKeystore.generate(Files.createDirectory(dir.resolve("b")), Clock.system());

        var ks = load(first);
        var alias = ks.aliases().nextElement();
        assertTrue(ks.isKeyEntry(alias), "keystore must hold a private key entry");
        assertNotNull(ks.getKey(alias, first.password().toCharArray()));

        assertNotEquals(first.password(), second.password(), "password must differ per run");
        assertEquals(48, first.password().length());
        assertNotEquals(certificate(first).getPublicKey(), certificate(second).getPublicKey(),
                        "each run must generate a new key pair");
    }

    @Test
    void runProcessKillsAChildThatDoesNotExit() throws Exception {
        // A single-file Java program: writes its pid, then sleeps far longer than the timeout.
        var source = dir.resolve("Sleeper.java");
        var pidFile = dir.resolve("sleeper.pid");
        Files.writeString(source, """
            public class Sleeper {
                public static void main(String[] args) throws Exception {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]), Long.toString(ProcessHandle.current().pid()));
                    Thread.sleep(120_000);
                }
            }
            """);
        var javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = java.util.List.of(javaBin, source.toString(), pidFile.toString());

        long begin = System.nanoTime();
        var ex = assertThrows(java.io.IOException.class,
                              () -> TestTlsKeystore.runProcess(command, java.util.Map.of(), dir.resolve("sleeper.out"), 5_000));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);

        assertTrue(ex.getMessage().contains("did not finish within 5000 ms"), ex.getMessage());
        assertTrue(elapsedMs < 30_000, "the timeout must fire, took " + elapsedMs + " ms");
        var pid = Long.parseLong(Files.readString(pidFile));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "child must be gone");
    }

    @Test
    void runProcessReportsNonZeroExitWithOutput() throws Exception {
        var javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var ex = assertThrows(java.io.IOException.class,
                              () -> TestTlsKeystore.runProcess(java.util.List.of(javaBin, "--no-such-option"), java.util.Map.of(),
                                                               dir.resolve("bad.out"), 30_000));
        assertTrue(ex.getMessage().contains("failed with exit"), ex.getMessage());
    }

    private static KeyStore load(TestTlsKeystore keystore) throws Exception {
        var ks = KeyStore.getInstance("JKS");
        try (InputStream in = Files.newInputStream(keystore.path())) {
            ks.load(in, keystore.password().toCharArray());
        }
        return ks;
    }

    private static X509Certificate certificate(TestTlsKeystore keystore) throws Exception {
        var ks = load(keystore);
        return (X509Certificate) ks.getCertificate(ks.aliases().nextElement());
    }
}
