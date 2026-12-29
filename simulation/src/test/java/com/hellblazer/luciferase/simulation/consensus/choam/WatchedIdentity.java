/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * A {@link DiskIdentity} that counts the calls on its key event log and records those made after it was closed.
 *
 * @author hal.hildebrand
 */
final class WatchedIdentity implements AutoCloseable {

    /** That of all identities in tests. */
    static final Supplier<char[]> PASSWORD = () -> "phase-1-test".toCharArray();

    private final AtomicBoolean closed     = new AtomicBoolean();
    private final AtomicLong    calls      = new AtomicLong();
    private final List<String>  afterClose = new CopyOnWriteArrayList<>();
    private       DiskIdentity  identity;

    private WatchedIdentity() {
    }

    static WatchedIdentity create(Path dir, SecureRandom entropy) {
        var watched = new WatchedIdentity();
        watched.identity = DiskIdentity.create(dir, entropy, PASSWORD, watched::around);
        return watched;
    }

    static WatchedIdentity load(Path dir, SecureRandom entropy) {
        var watched = new WatchedIdentity();
        watched.identity = DiskIdentity.load(dir, entropy, PASSWORD, watched::around);
        return watched;
    }

    private KERL.AppendKERL around(KERL.AppendKERL database) {
        return (KERL.AppendKERL) Proxy.newProxyInstance(KERL.AppendKERL.class.getClassLoader(),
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

    /** How many calls have been made on the KERL. */
    long calls() {
        return calls.get();
    }

    /** The calls made on the KERL after {@link #close()}, each of which reached a shut down database. */
    List<String> usesAfterClose() {
        return List.copyOf(afterClose);
    }

    ControlledIdentifierMember member() {
        return identity.member();
    }

    KERL.AppendKERL kerl() {
        return identity.kerl();
    }

    @Override
    public void close() {
        closed.set(true);
        identity.close();
    }
}
