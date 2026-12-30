/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.jks.FileKeyStore;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A member identity that lives in one directory: the keys in a JCEKS keystore, the key event log (KERL) in an H2 file
 * database written through Delos's {@code UniKERLDirect}, and the identifier in a file of its own. {@link #load} builds
 * the member from those files alone, so a restarted member keeps its digest (RDR-025 phase 1, D17).
 * <p>
 * The password is that of the keystore. The key event log is not secret.
 * <p>
 * Whoever has the identity open holds a lock on the file {@code lock} in the directory, so that a second process, or a
 * second use in this one, is refused: two members with one identity would contradict each other (RDR-025, "Failures").
 *
 * @author hal.hildebrand
 */
public final class DiskIdentity implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(DiskIdentity.class);

    private static final String KEYSTORE   = "keys.jceks";
    private static final String KERL_DB    = "kerl";
    private static final String IDENTIFIER = "identifier.bin";
    private static final String LOCK       = "lock";

    /**
     * The directories this process has open. A second channel to a lock file that this process holds must not be opened:
     * on some systems closing it would let go of the lock of the first one.
     */
    private static final Set<Path> OPEN = ConcurrentHashMap.newKeySet();

    private final Connection                 connection;
    private final KERL.AppendKERL            kerl;
    private final ControlledIdentifierMember member;
    private final Held                       held;

    private DiskIdentity(Connection connection, KERL.AppendKERL kerl, ControlledIdentifierMember member, Held held) {
        this.connection = connection;
        this.kerl = kerl;
        this.member = member;
        this.held = held;
    }

    /** The lock on a directory. */
    private record Held(Path directory, FileChannel channel) {

        /** @throws IllegalStateException the directory is in use, by this process or another */
        static Held of(Path dir) throws IOException {
            var directory = dir.toRealPath();
            if (!OPEN.add(directory)) {
                throw inUse(dir);
            }
            var taken = false;
            FileChannel channel = null;
            try {
                channel = FileChannel.open(directory.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                if (channel.tryLock() == null) {
                    throw inUse(dir);
                }
                taken = true;
                return new Held(directory, channel);
            } catch (OverlappingFileLockException e) {
                throw inUse(dir);
            } finally {
                if (!taken) {
                    try {
                        if (channel != null) {
                            channel.close();
                        }
                    } finally {
                        OPEN.remove(directory);
                    }
                }
            }
        }

        private static IllegalStateException inUse(Path dir) {
            return new IllegalStateException("The identity in " + dir + " is in use: another node has it open");
        }

        /** Closing the channel releases its lock. */
        void release() {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                OPEN.remove(directory);
            }
        }
    }

    /** Make a new identity and write it into the empty directory. */
    public static DiskIdentity create(Path dir, SecureRandom entropy, Supplier<char[]> password) {
        return create(dir, entropy, password, UnaryOperator.identity());
    }

    /** @param around what the member uses in place of the key event log */
    static DiskIdentity create(Path dir, SecureRandom entropy, Supplier<char[]> password,
                               UnaryOperator<KERL.AppendKERL> around) {
        Held held = null;
        Connection connection = null;
        var made = false;
        try {
            Files.createDirectories(dir);
            held = Held.of(dir);
            var file = dir.resolve(KEYSTORE);
            if (Files.exists(file)) {
                throw new IllegalStateException("An identity already exists in " + dir);
            }
            var keys = KeyStore.getInstance("JCEKS");
            keys.load(null, password.get());
            var keyStore = new FileKeyStore(keys, password, file.toFile());

            connection = open(dir);
            var database = new H2Database();
            database.setConnection(new JdbcConnection(connection));
            // closing Liquibase closes its connection, so the KERL opens its own
            try (var liquibase = new Liquibase("/stereotomy/initialize.xml", new ClassLoaderResourceAccessor(),
                                               database)) {
                liquibase.update((String) null);
            }
            connection = open(dir);
            var kerl = around.apply(new UniKERLDirect(connection, DigestAlgorithm.DEFAULT));
            var identifier = new StereotomyImpl(keyStore, kerl, entropy).newIdentifier();
            Files.write(dir.resolve(IDENTIFIER), identifier.getIdentifier().toIdent().toByteArray());
            var identity = new DiskIdentity(connection, kerl, new ControlledIdentifierMember(identifier), held);
            made = true;
            return identity;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create an identity in " + dir, e);
        } finally {
            if (!made) {
                abandon(connection, held);
            }
        }
    }

    /** Build the member from the files in the directory and nothing else. */
    public static DiskIdentity load(Path dir, SecureRandom entropy, Supplier<char[]> password) {
        return load(dir, entropy, password, UnaryOperator.identity());
    }

    /** @param around what the member uses in place of the key event log */
    static DiskIdentity load(Path dir, SecureRandom entropy, Supplier<char[]> password,
                               UnaryOperator<KERL.AppendKERL> around) {
        Held held = null;
        Connection connection = null;
        var made = false;
        try {
            held = Held.of(dir);
            var keys = KeyStore.getInstance("JCEKS");
            try (var in = Files.newInputStream(dir.resolve(KEYSTORE))) {
                keys.load(in, password.get());
            }
            var keyStore = new FileKeyStore(keys, password, dir.resolve(KEYSTORE).toFile());
            connection = open(dir);
            var kerl = around.apply(new UniKERLDirect(connection, DigestAlgorithm.DEFAULT));
            var identifier = (SelfAddressingIdentifier) Identifier.from(
            Ident.parseFrom(Files.readAllBytes(dir.resolve(IDENTIFIER))));
            var controlled = new StereotomyImpl(keyStore, kerl, entropy).controlOf(identifier);
            var identity = new DiskIdentity(connection, kerl, new ControlledIdentifierMember(controlled), held);
            made = true;
            return identity;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load the identity in " + dir, e);
        } finally {
            if (!made) {
                abandon(connection, held);
            }
        }
    }

    public ControlledIdentifierMember member() {
        return member;
    }

    public KERL.AppendKERL kerl() {
        return kerl;
    }

    /** A second call does nothing: the directory may have another holder by then. */
    @Override
    public synchronized void close() {
        if (!held.channel().isOpen()) {
            return;
        }
        try {
            shutdown(connection);
        } finally {
            held.release();
        }
    }

    /** What was opened for an identity that was not made. The failure that led here is the one to report. */
    private static void abandon(Connection connection, Held held) {
        try {
            if (connection != null && !connection.isClosed()) {
                shutdown(connection);
            }
        } catch (SQLException | IllegalStateException e) {
            logger.warn("Cannot close the KERL database of an identity that was not made", e);
        } finally {
            if (held != null) {
                held.release();
            }
        }
    }

    private static void shutdown(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            // Close the file database, so that a later load opens the files and not a live instance of them
            statement.execute("SHUTDOWN");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot shut down the KERL database", e);
        }
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot close the KERL connection", e);
        }
    }

    private static Connection open(Path dir) throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + dir.resolve(KERL_DB).toAbsolutePath(), "", "");
    }
}
