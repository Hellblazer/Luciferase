/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.ghost.TetPointDistance;

import javax.vecmath.Point3f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which machine has which region of the world, as the simulation on one machine knows it. A camera server decides by it
 * which machine a camera is on, and whose entities it may still show. Immutable.
 *
 * @author hal.hildebrand
 */
public final class CameraMap {

    /**
     * @param name the same wherever this machine is spoken of
     * @param run  the lowest number of its runs that is not over: what an earlier one says about its entities is not shown
     */
    public record Machine(String name, long run) {
        public Machine {
            Objects.requireNonNull(name, "name");
        }
    }

    /** @param machine the name of the machine that has the region */
    public record Region(Tet cell, String machine) {
        public Region {
            Objects.requireNonNull(cell, "cell");
            Objects.requireNonNull(machine, "machine");
        }
    }

    private static final int REGION_BYTES = 18;

    private final List<Machine>        machines;
    private final List<Region>         regions;
    private final Map<String, Long>    runs   = new HashMap<>();
    private final Map<String, Cell[]>  places = new HashMap<>();

    /** @throws IllegalArgumentException if a region's machine is not among the {@code machines}, or one is there twice */
    public CameraMap(List<Machine> machines, List<Region> regions) {
        this.machines = List.copyOf(machines);
        this.regions = List.copyOf(regions);
        var cells = new HashMap<String, List<Cell>>();
        for (var machine : this.machines) {
            if (runs.put(machine.name(), machine.run()) != null) {
                throw new IllegalArgumentException("machine " + machine.name() + " is there twice");
            }
            cells.put(machine.name(), new ArrayList<>());
        }
        for (var region : this.regions) {
            var of = cells.get(region.machine());
            if (of == null) {
                throw new IllegalArgumentException("no machine " + region.machine());
            }
            of.add(Cell.of(region.cell()));
        }
        cells.forEach((name, of) -> places.put(name, of.toArray(Cell[]::new)));
    }

    /** Whether that run of the machine may still say where its entities are. True for a machine that is not in the map. */
    boolean speaks(String machine, long run) {
        var least = runs.get(machine);
        return least == null || run >= least;
    }

    /** How far {@code at} is from the machine's nearest region: 0 inside one, infinity if it has none. */
    double distance(String machine, Point3f at) {
        var of = places.get(machine);
        return of == null ? Double.POSITIVE_INFINITY : Math.sqrt(distanceSquared(of, at, Double.POSITIVE_INFINITY));
    }

    /** How far {@code at} is from the nearest region of any machine but this one. */
    double others(String machine, Point3f at) {
        double best = Double.POSITIVE_INFINITY;
        for (var place : places.entrySet()) {
            if (!place.getKey().equals(machine)) {
                best = distanceSquared(place.getValue(), at, best);
            }
        }
        return Math.sqrt(best);
    }

    /** The machine with the region nearest to {@code at}, if that is nearer than {@code than}; null if there is none. */
    String nearest(Point3f at, double than) {
        String nearest = null;
        double best = than * than;
        for (var machine : machines) {
            double d = distanceSquared(places.get(machine.name()), at, best);
            if (d < best) {
                best = d;
                nearest = machine.name();
            }
        }
        return nearest;
    }

    private static double distanceSquared(Cell[] cells, Point3f at, double best) {
        for (var cell : cells) {
            if (cell.boxDistanceSquared(at) < best) {
                best = Math.min(best, TetPointDistance.distanceSquared(cell.tet, at.x, at.y, at.z));
                if (best == 0) {
                    break;
                }
            }
        }
        return best;
    }

    /** Little-endian: the machines (their number, then run and name of each), then the regions (cell and index of the machine). */
    ByteBuffer write() {
        var names = machines.stream().map(m -> m.name().getBytes(StandardCharsets.UTF_8)).toList();
        int bytes = 8 + REGION_BYTES * regions.size() + names.stream().mapToInt(n -> 12 + n.length).sum();
        var out = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(machines.size());
        var index = new HashMap<String, Integer>();
        for (int i = 0; i < machines.size(); i++) {
            index.put(machines.get(i).name(), i);
            out.putLong(machines.get(i).run()).putInt(names.get(i).length).put(names.get(i));
        }
        out.putInt(regions.size());
        for (var region : regions) {
            var tet = region.cell();
            out.putInt(tet.x).putInt(tet.y).putInt(tet.z).put(tet.l).put(tet.type).putInt(index.get(region.machine()));
        }
        return out.flip();
    }

    static CameraMap read(ByteBuffer in) {
        in.order(ByteOrder.LITTLE_ENDIAN);
        var machines = new ArrayList<Machine>();
        for (int n = in.getInt(); n > 0; n--) {
            long run = in.getLong();
            var name = new byte[in.getInt()];
            in.get(name);
            machines.add(new Machine(new String(name, StandardCharsets.UTF_8), run));
        }
        var regions = new ArrayList<Region>();
        for (int n = in.getInt(); n > 0; n--) {
            var tet = new Tet(in.getInt(), in.getInt(), in.getInt(), in.get(), in.get());
            regions.add(new Region(tet, machines.get(in.getInt()).name()));
        }
        return new CameraMap(machines, regions);
    }

    /** A region with the box around it, at which most searches end. */
    private record Cell(Tet tet, int lowX, int lowY, int lowZ, int highX, int highY, int highZ) {

        static Cell of(Tet tet) {
            int lx = Integer.MAX_VALUE, ly = lx, lz = lx, hx = Integer.MIN_VALUE, hy = hx, hz = hx;
            for (var c : tet.coordinates()) {
                lx = Math.min(lx, c.x);
                ly = Math.min(ly, c.y);
                lz = Math.min(lz, c.z);
                hx = Math.max(hx, c.x);
                hy = Math.max(hy, c.y);
                hz = Math.max(hz, c.z);
            }
            return new Cell(tet, lx, ly, lz, hx, hy, hz);
        }

        double boxDistanceSquared(Point3f p) {
            double dx = Math.max(0, Math.max((double) lowX - p.x, (double) p.x - highX));
            double dy = Math.max(0, Math.max((double) lowY - p.y, (double) p.y - highY));
            double dz = Math.max(0, Math.max((double) lowZ - p.z, (double) p.z - highZ));
            return dx * dx + dy * dy + dz * dz;
        }
    }
}
