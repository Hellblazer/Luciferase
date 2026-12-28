/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every step that any node computes for an entity, checked against the one before it, whichever node that was on. It
 * sees where the entity was, and which version the node ran it at by its own map; not its velocity.
 * <p>
 * An entity's version counts its applied moves, so the versions it is run at tell the order in which nodes owned it. Two
 * things are then wrong at the moment they happen: a step by another node at a version that has been run already, which
 * is an entity run twice, and a step that does not begin where the last one ended, which is motion lost or made up on the
 * way between nodes.
 * <p>
 * Two things lose motion by design (RDR-025, "The state message" and "Restart"). A node that starts again may take an
 * entity up where its present version began, if the source sends its state again, or else from the snapshot of the move
 * that made that version. And once the log says that the source has lost the state, the owner starts from that snapshot.
 * Those are counted. The second is allowed to any node that has ever started again, also one that had taken the state up
 * since. To know the snapshot, and whether the log still waits for the state, this is told what the log
 * decided by every node that applies it.
 *
 * @author hal.hildebrand
 */
final class EntityHistory {

    /** One start of one node. */
    record Incarnation(Digest node, int start) {
    }

    /**
     * What the log says of one version of an entity.
     *
     * @param settled  whether the log no longer waits for the state
     * @param released whether that is because the source has lost it
     */
    private record Decided(Point3d snapshot, boolean settled, boolean released) {
    }

    /** @param origin where the first step at this version began */
    private record Step(Incarnation by, long version, Point3d origin, Point3d end, long nanos) {
    }

    private final Map<String, Step>             last       = new ConcurrentHashMap<>();
    private final Map<String, Decided>          decided    = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long>   pauses     = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> rewound    = new ConcurrentLinkedQueue<>();
    private final Set<String>                   moved      = ConcurrentHashMap.newKeySet();

    /**
     * A node applied a move. Each of them says the same, so all but the first are ignored.
     *
     * @param version  the entity's version after it
     * @param snapshot where the entity was when the move was proposed
     * @param awaited  whether the log waits for the entity's state from then on
     */
    void moved(String entityId, long version, Point3d snapshot, boolean awaited) {
        decided.putIfAbsent(key(entityId, version), new Decided(new Point3d(snapshot), !awaited, false));
    }

    /**
     * A node applied an arrival or a release. It may be the first to, or a node that applies the log again.
     *
     * @param version the version for which the state was awaited
     */
    void settled(String entityId, long version, boolean released) {
        decided.computeIfPresent(key(entityId, version),
                                 (k, was) -> was.settled ? was : new Decided(was.snapshot, true, released));
    }

    private static String key(String entityId, long version) {
        return entityId + "@" + version;
    }

    /**
     * @param version the entity's version in the maps of the node that ran it
     * @param nanos   when the step was computed, from {@link System#nanoTime}
     */
    void step(String entityId, Incarnation by, long version, Point3d begin, Point3d end, long nanos) {
        last.compute(entityId, (id, before) -> {
            if (before != null) {
                check(id, before, by, version, begin, nanos);
            }
            var origin = before != null && before.version == version ? before.origin : new Point3d(begin);
            return new Step(by, version, origin, new Point3d(end), nanos);
        });
    }

    private void check(String id, Step before, Incarnation by, long version, Point3d begin, long nanos) {
        var sameNode = before.by.node().equals(by.node());
        if (version < before.version || version == before.version && !sameNode) {
            violations.add("%s ran twice: at version %d on %s after version %d on %s".formatted(id, version, by,
                                                                                               before.version,
                                                                                               before.by));
        } else if (sameNode && by.start() < before.by.start()) {
            violations.add("%s ran on %s after that node had started again as %s".formatted(id, by, before.by));
        } else if (!begin.equals(before.end)) {
            boolean restarted = sameNode && by.start() > before.by.start();
            if (restarted && version == before.version && begin.equals(before.origin)
                || !by.equals(before.by) && mayBeginAtTheSnapshot(id, by, version, begin)) {
                rewound.add(id);
            } else if (restarted) {
                violations.add("%s was taken up at the wrong place: version %d on %s begins at %s, version %d began at %s and ended at %s".formatted(
                id, version, by, begin, before.version, before.origin, before.end));
            } else {
                violations.add("%s jumped: version %d on %s begins at %s, version %d on %s ended at %s".formatted(
                id, version, by, begin, before.version, before.by, before.end));
            }
        }
        if (!sameNode) {
            pauses.add(nanos - before.nanos);
            moved.add(id);
        }
    }

    private boolean mayBeginAtTheSnapshot(String id, Incarnation by, long version, Point3d begin) {
        var log = decided.get(key(id, version));
        return log != null && log.settled && (log.released || by.start() > 0) && begin.equals(log.snapshot);
    }

    /** What went wrong, in the order it happened; empty if nothing did. */
    List<String> violations() {
        return List.copyOf(violations);
    }

    /** Whether the entity has ever been run by two nodes, one after the other. */
    boolean moved(String entityId) {
        return moved.contains(entityId);
    }

    /** For each time an entity changed nodes, the nanoseconds between its last step on the one and its first on the other. */
    List<Long> pauses() {
        return new ArrayList<>(pauses);
    }

    /** How often an entity went on from an earlier place, because a node had stopped and lost what it had of it. */
    int rewound() {
        return rewound.size();
    }
}
