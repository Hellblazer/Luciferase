/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;

import javax.vecmath.Point3d;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What one start of one node did, one JSON object to a line, for {@link RecordCheck} to put together with what the other
 * nodes did. Each line is handed to the system as it is written, so a process that is killed loses none.
 * <p>
 * The steps of an entity are not written one by one. A <em>stint</em> is all steps by one run of a node at one version
 * of the entity. Its first step is written as it is made, and its last once the entity has stood still for
 * {@link #STILL_NANOS}; a <em>resume</em> takes that back if it moves again. So a stint that a kill cuts short may be left without its end. That the steps in between follow
 * one another is checked here.
 * <p>
 * Times are nanoseconds since 1970 by the machine's clock, so comparing two machines needs their clocks kept together.
 *
 * @author hal.hildebrand
 */
final class NodeRecords implements EntitySteps, AutoCloseable {

    /** Longer than any tick is meant to be late. */
    static final long STILL_NANOS = 500_000_000L;

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Stint {
        private final Incarnation by;
        private final long        version;
        private final Point3d     end;
        private       long        nanos;
        private       boolean     written;

        private Stint(Incarnation by, long version, Point3d end, long nanos) {
            this.by = by;
            this.version = version;
            this.end = end;
            this.nanos = nanos;
        }
    }

    private final BufferedWriter     out;
    private final Map<String, Stint> stints = new HashMap<>();
    private       boolean            closed;

    NodeRecords(Path directory, int start) throws IOException {
        out = Files.newBufferedWriter(directory.resolve("records-" + start + ".jsonl"), StandardOpenOption.CREATE_NEW);
    }

    @Override
    public synchronized void step(String id, Incarnation by, long version, Point3d begin, Point3d end, long nanos) {
        var stint = stints.get(id);
        if (stint != null && stint.version == version && stint.by.equals(by)) {
            if (!stint.end.equals(begin)) {
                violation("%s jumped: version %d on %s went on at %s, having ended at %s".formatted(id, version, by, begin,
                                                                                                 stint.end));
            }
            if (stint.written) {
                write("resume", "entity", id);
                stint.written = false;
            }
            stint.end.set(end);
            stint.nanos = nanos;
            return;
        }
        if (stint != null) {
            if (version < stint.version) {
                violation("%s went back: version %d on %s after version %d".formatted(id, version, by, stint.version));
            }
            end(id, stint);
        }
        write("begin", "entity", id, "version", version, "time", wall(nanos), "place", place(begin));
        stints.put(id, new Stint(by, version, new Point3d(end), nanos));
    }

    @Override
    public void moved(String id, long version, Point3d snapshot, boolean awaited) {
        write("moved", "entity", id, "version", version, "place", place(snapshot), "awaited", awaited);
    }

    @Override
    public void settled(String id, long version, boolean released) {
        write("settled", "entity", id, "version", version, "released", released);
    }

    /** The stint ends here: if the entity comes back at the same version, that is another one. */
    @Override
    public synchronized void given(String id, Incarnation by, long version, Digest to, long nanos) {
        var stint = stints.remove(id);
        if (stint != null) {
            end(id, stint);
        }
        write("given", "entity", id, "version", version, "to", to.toString());
    }

    @Override
    public void opened(Incarnation by, long run) {
        write("opened", "run", run);
    }

    @Override
    public void over(Digest node, long run) {
        write("over", "run", run);
    }

    /** Write the ends of the stints whose entities have stood still; to be called about every second. */
    synchronized void sweep() {
        var now = System.nanoTime();
        stints.forEach((id, stint) -> {
            if (now - stint.nanos > STILL_NANOS) {
                end(id, stint);
            }
        });
    }

    private void end(String id, Stint stint) {
        if (!stint.written) {
            write("end", "entity", id, "version", stint.version, "time", wall(stint.nanos), "place", place(stint.end));
            stint.written = true;
        }
    }

    void violation(String what) {
        write("violation", "what", what);
    }

    /** A point in the node's life, by its name. */
    void phase(String name) {
        write("phase", "name", name);
    }

    void created(Collection<String> ids) {
        write("created", "entities", ids);
    }

    /** Write a line of this kind with these names and values, in turn. After {@link #close} nothing is written. */
    synchronized void write(String kind, Object... fields) {
        if (closed) {
            return;
        }
        var line = new LinkedHashMap<String, Object>();
        line.put("kind", kind);
        line.put("at", wall(System.nanoTime()));
        for (int i = 0; i < fields.length; i += 2) {
            line.put(Objects.toString(fields[i]), fields[i + 1]);
        }
        try {
            out.write(JSON.writeValueAsString(line));
            out.newLine();
            out.flush();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(kind, e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static double[] place(Point3d at) {
        return new double[] { at.x, at.y, at.z };
    }

    /** The machine's clock at a reading of {@link System#nanoTime} a short while ago. */
    private static long wall(long nanos) {
        var now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano() - (System.nanoTime() - nanos);
    }

    /** Write the ends of all stints, and nothing more. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        stints.forEach(this::end);
        closed = true;
        try {
            out.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
