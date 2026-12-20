/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Generates a throwaway self-signed EC or Ed25519 key and certificate at test time with the JDK's own {@code keytool}, so no key
 * material is committed. The JDK has no public certificate-builder API, and {@code lucien-distributed} carries no
 * certificate library.
 *
 * @author hal.hildebrand
 */
public final class TestCertificates {

    private static final String PASSWORD = "changeit";

    /** A generated member identity: its private key and self-signed certificate. */
    public record Identity(PrivateKey key, X509Certificate certificate) {

        /** Hex SHA-256 of the DER certificate, the pin a test {@code PeerVerifier} compares against. */
        public String fingerprint() {
            return TestCertificates.fingerprint(certificate);
        }
    }

    private TestCertificates() {
    }

    public static String fingerprint(X509Certificate certificate) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param commonName the certificate's CN
     * @param workDir a directory the keystore is written to (a JUnit {@code @TempDir})
     */
    public static Identity generate(String commonName, Path workDir) throws Exception {
        return generate(commonName, workDir, "EC");
    }

    /**
     * @param keyAlgorithm {@code EC} (P-256) or {@code Ed25519}, the algorithm of a Delos member certificate
     */
    public static Identity generate(String commonName, Path workDir, String keyAlgorithm) throws Exception {
        var keystore = workDir.resolve(commonName + ".p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var command = new java.util.ArrayList<>(List.of(keytool, "-genkeypair", "-alias", "member", "-keyalg",
                                                         keyAlgorithm));
        if (keyAlgorithm.equals("EC")) {
            command.addAll(List.of("-groupname", "secp256r1"));
        }
        command.addAll(List.of("-dname", "CN=" + commonName, "-validity", "2", "-storetype", "PKCS12", "-keystore",
                               keystore.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD));
        // keytool writes to a file, so the 60 second limit below applies to a hung keytool; reading its pipe first
        // would block until it exited
        var log = workDir.resolve(commonName + ".keytool.log");
        var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("keytool did not finish in 60 seconds: " + Files.readString(log));
        }
        if (process.exitValue() != 0) {
            throw new IOException("keytool failed: " + Files.readString(log));
        }
        var store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            store.load(in, PASSWORD.toCharArray());
        }
        return new Identity((PrivateKey) store.getKey("member", PASSWORD.toCharArray()),
                            (X509Certificate) store.getCertificate("member"));
    }
}
