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

package com.hellblazer.luciferase.common.grpc;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/**
 * Two throwaway, distinct EC self-signed certificates (CN=luciferase-test and CN=luciferase-test-b) for tests that
 * only need a certificate object to hand to a {@link PeerVerifier}. No private key is kept for the second.
 *
 * @author hal.hildebrand
 */
final class FixtureCertificates {

    private static final String A = """
        -----BEGIN CERTIFICATE-----
        MIIBxTCCAWugAwIBAgIUSJNl7QU354hZbcNYf3iUuWi26HswCgYIKoZIzj0EAwIw
        NzEYMBYGA1UEAwwPbHVjaWZlcmFzZS10ZXN0MRswGQYKCZImiZPyLGQBAQwLdGVz
        dC1tZW1iZXIwIBcNMjYwNTI1MTU0MTU5WhgPMjEyNjA1MDExNTQxNTlaMDcxGDAW
        BgNVBAMMD2x1Y2lmZXJhc2UtdGVzdDEbMBkGCgmSJomT8ixkAQEMC3Rlc3QtbWVt
        YmVyMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAElsNuMitnEFzulXZDXJhkHqbC
        kWDr/hcDRLvPtXrXSYpJOmEKB7YDBzTtZsiWxlAKP281bMzDRixltHkGNm/w7KNT
        MFEwHQYDVR0OBBYEFENQByxeLJtrYTtNlKKWrIBhg5HkMB8GA1UdIwQYMBaAFENQ
        ByxeLJtrYTtNlKKWrIBhg5HkMA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwID
        SAAwRQIhALpV3QSUouQ6F5vNtCF5H7jEGwHFzmVeXQpBIfYdoFulAiAMkz16j7tV
        rrMLPIOdjMe2d4NGkUSfnwX/S9EW1TQntw==
        -----END CERTIFICATE-----
        """;

    private static final String B = """
        -----BEGIN CERTIFICATE-----
        MIIBbjCCARSgAwIBAgIUbZs8QLsCnc2eO7pZgSKVZ9rg4IcwCgYIKoZIzj0EAwIw
        HDEaMBgGA1UEAwwRbHVjaWZlcmFzZS10ZXN0LWIwIBcNMjYxMjIwMTUzMDEzWhgP
        MjEyNjExMjYxNTMwMTNaMBwxGjAYBgNVBAMMEWx1Y2lmZXJhc2UtdGVzdC1iMFkw
        EwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEGCLSJDStDtmOuhOEqHJ76Xwbr6KtsPP7
        PnK7mZqvcSMGtD/PT/E8HtLbRWBWPSQqkY2+kgYDZlLnL6FONpR9w6MyMDAwHQYD
        VR0OBBYEFJkDvuS+NsXRt2QPYNNFrPe2T6nbMA8GA1UdEwEB/wQFMAMBAf8wCgYI
        KoZIzj0EAwIDSAAwRQIhAIJ65vBnkjZGxBtx0NsF6MgnsTip+Bn3eJFhmMddtUBs
        AiALrwSdQO3akThkQqGn+dNrIsZj2rvmjUZ+kmJhw8EOqg==
        -----END CERTIFICATE-----

        """;

    private FixtureCertificates() {
    }

    static X509Certificate a() {
        return parse(A);
    }

    static X509Certificate b() {
        return parse(B);
    }

    private static X509Certificate parse(String pem) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                                                       .generateCertificate(new ByteArrayInputStream(
                                                           pem.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
