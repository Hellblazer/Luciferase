/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.common.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class TestCredentialsTest {

    @Test
    void certificateIsSelfSignedEcAndValidNow() throws Exception {
        var cert = TestCredentials.certificate();

        assertEquals("CN=luciferase-test", cert.getSubjectX500Principal().getName());
        assertEquals(cert.getSubjectX500Principal(), cert.getIssuerX500Principal(), "self-signed");
        assertEquals("SHA256withECDSA", cert.getSigAlgName());
        assertTrue(cert.getPublicKey() instanceof ECPublicKey, "EC public key");
        cert.checkValidity();
        cert.verify(cert.getPublicKey());
    }

    @Test
    void privateKeyMatchesTheCertificate() throws Exception {
        var key = TestCredentials.privateKey();
        var cert = TestCredentials.certificate();
        assertTrue(key instanceof ECPrivateKey, "EC private key");

        var message = new byte[] {1, 2, 3, 4};
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(message);
        var signature = signer.sign();

        var verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(cert.getPublicKey());
        verifier.update(message);
        assertTrue(verifier.verify(signature), "a signature by the key must verify with the certificate's public key");
    }

    @Test
    void oneKeyPairPerJvm() {
        assertSame(TestCredentials.certificate(), TestCredentials.certificate());
        assertSame(TestCredentials.privateKey(), TestCredentials.privateKey());
    }

    @Test
    void generateLeavesNothingBehind(@TempDir Path parent) throws Exception {
        var entry = TestCredentials.generate(parent);

        assertNotNull(entry.getPrivateKey());
        assertNotNull(entry.getCertificate());
        try (var left = Files.list(parent)) {
            assertEquals(0, left.count(), "the keystore directory must be deleted when generate returns");
        }
    }

    @Test
    void passwordIsNotOnTheCommandLine(@TempDir Path parent) {
        var password = "s3cr3t-password-value";

        var builder = TestCredentials.keytoolProcess(parent.resolve("store.p12"), parent.resolve("out"), password);

        for (var argument : builder.command()) {
            assertFalse(argument.contains(password), "argument leaks the password: " + argument);
        }
        assertEquals(password, builder.environment().get("TEST_CREDENTIALS_STOREPASS"));
    }
}
