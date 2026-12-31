/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two processes on one identity directory would be one member with two states: the second does not start (RDR-025,
 * "Failures").
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class DiskIdentityTest {

    private static final int REFUSED = 3;

    @TempDir
    private Path directory;

    /** A process of its own that loads the identity and says whether it could. */
    public static final class Opener {
        public static void main(String[] args) {
            try (var identity = DiskIdentity.load(Path.of(args[0]), new SecureRandom(), WatchedIdentity.PASSWORD)) {
                System.out.println("loaded " + identity.member().getId());
                System.exit(0);
            } catch (IllegalStateException e) {
                System.out.println(e.getMessage());
                System.exit(REFUSED);
            }
        }
    }

    private record Outcome(int status, String said) {
    }

    @Test
    void aSecondProcessOnTheSameIdentityIsRefusedWhileTheFirstHasIt() throws Exception {
        var keys = directory.resolve("identity");
        create(keys).close();

        try (var held = load(keys, WatchedIdentity.PASSWORD)) {
            var refused = open(keys);
            assertEquals(REFUSED, refused.status(), refused.said());
            assertTrue(refused.said().contains("in use"), refused.said());

            // and in the same process, which must not let go of the lock of the first one
            var again = assertThrows(IllegalStateException.class, () -> load(keys, WatchedIdentity.PASSWORD));
            assertTrue(again.getMessage().contains("in use"), again.getMessage());
            var after = open(keys);
            assertEquals(REFUSED, after.status(), after.said());
            // the key event log has a lock of its own, which would refuse it too: the identity's has to
            assertTrue(after.said().contains("in use"), after.said());
        }
        var free = open(keys);
        assertEquals(0, free.status(), free.said());
    }

    @Test
    void anIdentityInUseCannotBeCreatedOver() {
        var keys = directory.resolve("identity");
        try (var held = create(keys)) {
            var refused = assertThrows(IllegalStateException.class, () -> create(keys));
            assertTrue(refused.getMessage().contains("in use"), refused.getMessage());
        }
    }

    @Test
    void aLoadThatFailsDoesNotKeepTheDirectory() {
        var keys = directory.resolve("identity");
        create(keys).close();

        // a wrong password fails in the keystore, after the directory has been taken
        assertThrows(RuntimeException.class, () -> load(keys, () -> "not the password".toCharArray()));
        assertDoesNotThrow(() -> load(keys, WatchedIdentity.PASSWORD).close());
    }

    @Test
    void aSecondCloseDoesNotLetGoOfALaterHoldersLock() throws Exception {
        var keys = directory.resolve("identity");
        create(keys).close();
        var first = load(keys, WatchedIdentity.PASSWORD);
        first.close();

        try (var held = load(keys, WatchedIdentity.PASSWORD)) {
            assertDoesNotThrow(first::close);
            var again = assertThrows(IllegalStateException.class, () -> load(keys, WatchedIdentity.PASSWORD));
            assertTrue(again.getMessage().contains("in use"), again.getMessage());
            var other = open(keys);
            assertEquals(REFUSED, other.status(), other.said());
            assertTrue(other.said().contains("in use"), other.said());
        }
    }

    @Test
    void aLoadThatFailsAfterTheDatabaseIsOpenClosesIt() throws Exception {
        var keys = directory.resolve("identity");
        create(keys).close();
        var identifier = keys.resolve("identifier.bin");
        var kept = Files.readAllBytes(identifier);
        Files.delete(identifier);
        assertThrows(RuntimeException.class, () -> load(keys, WatchedIdentity.PASSWORD));
        Files.write(identifier, kept);

        var other = open(keys); // an open database would refuse another process

        assertEquals(0, other.status(), other.said());
    }

    private static DiskIdentity create(Path keys) {
        return DiskIdentity.create(keys, new SecureRandom(), WatchedIdentity.PASSWORD);
    }

    private static DiskIdentity load(Path keys, Supplier<char[]> password) {
        return DiskIdentity.load(keys, new SecureRandom(), password);
    }

    private Outcome open(Path keys) throws IOException, InterruptedException {
        var said = directory.resolve("opener.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx128m",
                                         "-cp", System.getProperty("java.class.path"), Opener.class.getName(),
                                         keys.toString()).redirectErrorStream(true).redirectOutput(said.toFile()).start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "the second process did not end");
        } finally {
            process.destroyForcibly();
        }
        return new Outcome(process.exitValue(), Files.readString(said, StandardCharsets.UTF_8));
    }
}
