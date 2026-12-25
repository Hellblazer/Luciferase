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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * A member identity that lives in one directory: the keys in a JCEKS keystore, the key event log (KERL) in an H2 file
 * database written through Delos's {@code UniKERLDirect}, and the identifier in a file of its own. {@link #load} builds
 * the member from those files alone, so a restarted member keeps its digest (RDR-025 phase 1, D17).
 * <p>
 * The keystore password is fixed in the test. A deployment has to supply its own.
 *
 * @author hal.hildebrand
 */
final class DiskIdentity implements AutoCloseable {

    private static final String KEYSTORE   = "keys.jceks";
    private static final String KERL_DB    = "kerl";
    private static final String IDENTIFIER = "identifier.bin";

    private static final Supplier<char[]> PASSWORD = () -> "phase-1-test".toCharArray();

    private final Connection                 connection;
    private final KERL.AppendKERL            kerl;
    private final Watched                    watched;
    private final ControlledIdentifierMember member;

    private DiskIdentity(Connection connection, Watched watched, ControlledIdentifierMember member) {
        this.connection = connection;
        this.kerl = watched.kerl;
        this.watched = watched;
        this.member = member;
    }

    /** The KERL as its users see it, counting the calls and recording every one made after the identity was closed. */
    private static final class Watched {
        private final KERL.AppendKERL kerl;
        private final AtomicBoolean   closed     = new AtomicBoolean();
        private final AtomicLong      calls      = new AtomicLong();
        private final List<String>    afterClose = new CopyOnWriteArrayList<>();

        private Watched(KERL.AppendKERL database) {
            this.kerl = (KERL.AppendKERL) Proxy.newProxyInstance(KERL.AppendKERL.class.getClassLoader(),
                                                                 new Class<?>[] { KERL.AppendKERL.class },
                                                                 (proxy, method, args) -> {
                if (method.getDeclaringClass() != Object.class) {
                    calls.incrementAndGet();
                    if (closed.get()) {
                        afterClose.add(method.getName() + " by thread #" + Thread.currentThread().threadId());
                    }
                }
                try {
                    return method.invoke(database, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        }
    }

    /** How many calls have been made on the KERL. */
    long calls() {
        return watched.calls.get();
    }

    /** The calls made on the KERL after {@link #close()}, each of which reached a shut down database. */
    List<String> usesAfterClose() {
        return List.copyOf(watched.afterClose);
    }

    /** Make a new identity and write it into the empty directory. */
    static DiskIdentity create(Path dir, SecureRandom entropy) {
        try {
            Files.createDirectories(dir);
            var file = dir.resolve(KEYSTORE);
            if (Files.exists(file)) {
                throw new IllegalStateException("An identity already exists in " + dir);
            }
            var keys = KeyStore.getInstance("JCEKS");
            keys.load(null, PASSWORD.get());
            var keyStore = new FileKeyStore(keys, PASSWORD, file.toFile());

            var connection = open(dir);
            var database = new H2Database();
            database.setConnection(new JdbcConnection(connection));
            // closing Liquibase closes its connection, so the KERL opens its own
            try (var liquibase = new Liquibase("/stereotomy/initialize.xml", new ClassLoaderResourceAccessor(),
                                               database)) {
                liquibase.update((String) null);
            }
            connection = open(dir);
            var watched = new Watched(new UniKERLDirect(connection, DigestAlgorithm.DEFAULT));
            var identifier = new StereotomyImpl(keyStore, watched.kerl, entropy).newIdentifier();
            Files.write(dir.resolve(IDENTIFIER), identifier.getIdentifier().toIdent().toByteArray());
            return new DiskIdentity(connection, watched, new ControlledIdentifierMember(identifier));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create an identity in " + dir, e);
        }
    }

    /** Build the member from the files in the directory and nothing else. */
    static DiskIdentity load(Path dir, SecureRandom entropy) {
        try {
            var keys = KeyStore.getInstance("JCEKS");
            try (var in = Files.newInputStream(dir.resolve(KEYSTORE))) {
                keys.load(in, PASSWORD.get());
            }
            var keyStore = new FileKeyStore(keys, PASSWORD, dir.resolve(KEYSTORE).toFile());
            var connection = open(dir);
            var watched = new Watched(new UniKERLDirect(connection, DigestAlgorithm.DEFAULT));
            var identifier = (SelfAddressingIdentifier) Identifier.from(
            Ident.parseFrom(Files.readAllBytes(dir.resolve(IDENTIFIER))));
            var controlled = new StereotomyImpl(keyStore, watched.kerl, entropy).controlOf(identifier);
            return new DiskIdentity(connection, watched, new ControlledIdentifierMember(controlled));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load the identity in " + dir, e);
        }
    }

    ControlledIdentifierMember member() {
        return member;
    }

    KERL.AppendKERL kerl() {
        return kerl;
    }

    @Override
    public void close() {
        watched.closed.set(true);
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
