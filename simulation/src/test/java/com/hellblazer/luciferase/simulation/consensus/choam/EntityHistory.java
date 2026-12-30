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
import java.util.ArrayDeque;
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
 * entity up where its present version began, if the source sends its state again. Once the log no longer waits for that
 * state, it may start from the snapshot of the move that made the version: only the node that ran the entity last, in an
 * earlier start, and so had something of it to lose. And once the log says that the source has lost the state, any owner
 * starts from that snapshot. Those are counted. To know the snapshot, and whether the log still waits for the state,
 * this is told what the log decided by every node that applies it.
 * <p>
 * If the nodes make backups, the others take over from an evicted node. Its entities then go on at the version they had,
 * from a place where they have been before: the one in its last backup. If a node gives a region to another, its entities
 * go on there at the version they had too, from the very place where they were.
 * <p>
 * This is stricter than RDR-025 in one case. A target that takes a state up, reports that it has it without having run
 * the entity, and starts again goes on from the snapshot too ("Failures", a target that stops after the arrival is
 * recorded). The step before is then the source's, so this would report that the entity jumped. It is not told who
 * reported an arrival, and no node of these tests gets there: {@link OwnershipNode} runs what it has taken up in the
 * tick that submits the arrival, before it decides, its placement does not change and it removes nothing.
 *
 * @author hal.hildebrand
 */
final class EntityHistory implements EntitySteps {

    /** One start of one node; one that is evicted while it runs counts as started again. */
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

    /** Where an entity was after a step. */
    private record Place(Point3d at, long nanos) {
    }

    /** That the log has given the region of an entity to another node, which goes on with it at the same version. */
    private record Given(Incarnation by, long version, Digest to) {
    }

    /** So many places are remembered of each entity. */
    private static final int TRAIL = 400;

    private final Map<String, Step>             last       = new ConcurrentHashMap<>();
    private final Map<String, Decided>          decided    = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long>   pauses     = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> rewound    = new ConcurrentLinkedQueue<>();
    private final Set<String>                   moved      = ConcurrentHashMap.newKeySet();
    /** Where each entity has been of late, the oldest first; each list is used inside {@link #last}'s compute only. */
    private final Map<String, ArrayDeque<Place>> trails    = new ConcurrentHashMap<>();
    private final Map<String, Given>            given      = new ConcurrentHashMap<>();
    private final Map<Long, Incarnation>        runs       = new ConcurrentHashMap<>();
    private final Set<Incarnation>              over       = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long>   undone     = new ConcurrentLinkedQueue<>();

    /** Each node says the same of a move, so all but the first are ignored. */
    @Override
    public void moved(String entityId, long version, Point3d snapshot, boolean awaited) {
        decided.putIfAbsent(key(entityId, version), new Decided(new Point3d(snapshot), !awaited, false));
    }

    /**
     * The node may be the first to say so, or one that applies the log again. One that has only a checkpoint cannot tell
     * a release from an arrival, and says that it was none; so a release that another one tells of counts.
     */
    @Override
    public void settled(String entityId, long version, boolean released) {
        decided.computeIfPresent(key(entityId, version),
                                 (k, was) -> new Decided(was.snapshot, true, was.released || released));
    }

    @Override
    public void given(String entityId, Incarnation by, long version, Digest to, long nanos) {
        given.put(entityId, new Given(by, version, to));
    }

    @Override
    public void opened(Incarnation by, long run) {
        runs.put(run, by);
    }

    @Override
    public void over(Digest node, long run) {
        var by = runs.get(run);
        if (by != null) {
            over.add(by);
        }
    }

    private static String key(String entityId, long version) {
        return entityId + "@" + version;
    }

    @Override
    public void step(String entityId, Incarnation by, long version, Point3d begin, Point3d end, long nanos) {
        last.compute(entityId, (id, before) -> {
            if (before != null) {
                check(id, before, by, version, begin, nanos);
            }
            var trail = trails.computeIfAbsent(id, i -> new ArrayDeque<>());
            if (trail.isEmpty()) {
                trail.add(new Place(new Point3d(begin), nanos));
            }
            trail.add(new Place(new Point3d(end), nanos));
            if (trail.size() > TRAIL) {
                trail.removeFirst();
            }
            var origin = before != null && before.version == version ? before.origin : new Point3d(begin);
            return new Step(by, version, origin, new Point3d(end), nanos);
        });
    }

    private void check(String id, Step before, Incarnation by, long version, Point3d begin, long nanos) {
        var sameNode = before.by.node().equals(by.node());
        var takenOver = !by.equals(before.by) && over.contains(before.by);
        if (over.contains(by)) {
            violations.add("%s ran on %s after the log had evicted it".formatted(id, by));
        } else if (version < before.version || version == before.version && !sameNode && !takenOver
                                               && !new Given(before.by, version, by.node()).equals(given.get(id))) {
            violations.add("%s ran twice: at version %d on %s after version %d on %s".formatted(id, version, by,
                                                                                               before.version,
                                                                                               before.by));
        } else if (sameNode && by.start() < before.by.start()) {
            violations.add("%s ran on %s after that node had started again as %s".formatted(id, by, before.by));
        } else if (!begin.equals(before.end)) {
            boolean restarted = sameNode && by.start() > before.by.start();
            if (restarted && version == before.version && begin.equals(before.origin)
                || !by.equals(before.by) && mayBeginAtTheSnapshot(id, version, begin, restarted)) {
                rewound.add(id);
            } else if (takenOver && beenAt(id, begin)) {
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

    private boolean beenAt(String id, Point3d place) {
        for (var places = trails.get(id).descendingIterator(); places.hasNext(); ) {
            var was = places.next();
            if (was.at.equals(place)) {
                undone.add(trails.get(id).getLast().nanos - was.nanos);
                return true;
            }
        }
        return false;
    }

    /** @param restarted whether the step before was this node's, in an earlier start */
    private boolean mayBeginAtTheSnapshot(String id, long version, Point3d begin, boolean restarted) {
        var log = decided.get(key(id, version));
        return log != null && log.settled && (log.released || restarted) && begin.equals(log.snapshot);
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

    /** For each entity that a takeover set back to a backup, the nanoseconds of motion that were lost. */
    List<Long> undone() {
        return new ArrayList<>(undone);
    }

    /** How often an entity went on from an earlier place, because a node had stopped and lost what it had of it. */
    int rewound() {
        return rewound.size();
    }
}
