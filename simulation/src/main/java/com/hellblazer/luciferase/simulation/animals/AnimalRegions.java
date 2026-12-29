/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import java.util.stream.IntStream;
import java.util.stream.Collectors;
import com.hellblazer.luciferase.simulation.viz.camera.CameraMap;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The cells that an animal world is cut into, and which node hosts which at first: each gets one stretch of the
 * space-filling curve, so that neighbouring cells are mostly on one node. All nodes come to the same.
 */
public final class AnimalRegions {

    private static final int TYPES = 6;

    private final byte                level;
    private final List<TetreeKey<?>>  cells;

    /**
     * @param worldSize the world is the cube from 0 to this
     * @param cellEdge  the edge of the cubes that hold six cells each: a power of 2 that goes into the world's size
     */
    public AnimalRegions(float worldSize, int cellEdge) {
        byte at = 0;
        while (at < MortonCurve.MAX_REFINEMENT_LEVEL && Constants.lengthAtLevel(at) > cellEdge) {
            at++;
        }
        if (Constants.lengthAtLevel(at) != cellEdge || !(worldSize >= cellEdge) || worldSize % cellEdge != 0
            || worldSize > Constants.lengthAtLevel((byte) 0)) {
            throw new IllegalArgumentException("a world of " + worldSize + " in cells of " + cellEdge);
        }
        level = at;
        var all = new ArrayList<TetreeKey<?>>();
        for (int x = 0; x < worldSize; x += cellEdge) {
            for (int y = 0; y < worldSize; y += cellEdge) {
                for (int z = 0; z < worldSize; z += cellEdge) {
                    for (byte type = 0; type < TYPES; type++) {
                        all.add(new Tet(x, y, z, level, type).tmIndex());
                    }
                }
            }
        }
        all.sort(AnimalRegions::alongTheCurve);
        cells = List.copyOf(all);
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static int alongTheCurve(TetreeKey<?> a, TetreeKey<?> b) {
        return ((Comparable) a).compareTo(b);
    }

    /** @param nodes in an order that is the same on all of them */
    public List<PlacementEntry> placement(List<Digest> nodes) {
        if (nodes.isEmpty() || nodes.size() > cells.size()) {
            throw new IllegalArgumentException(nodes.size() + " nodes for " + cells.size() + " cells");
        }
        var placement = new ArrayList<PlacementEntry>();
        for (int i = 0; i < cells.size(); i++) {
            placement.add(new PlacementEntry(new UUID(level, i + 1), cells.get(i),
                                             nodes.get((int) ((long) i * nodes.size() / cells.size()))));
        }
        return List.copyOf(placement);
    }

    public TetreeKey<?> cellAt(Point3d position) {
        return Tet.locatePointS0Tree((float) position.x, (float) position.y, (float) position.z, level).tmIndex();
    }

    /** The regions for the cameras. A machine goes by its place in {@code nodes}. */
    static CameraMap forCameras(List<Digest> nodes, List<PlacementEntry> placement) {
        return new CameraMap(machines(nodes, placement),
                             placement.stream()
                                      .map(e -> new CameraMap.Region(e.cell().toTet(), Integer.toString(nodes.indexOf(e.node()))))
                                      .toList());
    }

    /**
     * The machines, and what of each may be shown. One without a region runs no animal, so what it says of any is old, as
     * when others have taken them over: no run of it is shown until it has one again.
     */
    static List<CameraMap.Machine> machines(List<Digest> nodes, List<PlacementEntry> placement) {
        var hosts = placement.stream().map(PlacementEntry::node).collect(Collectors.toSet());
        return IntStream.range(0, nodes.size()).mapToObj(i -> {
            boolean shown = placement.isEmpty() || hosts.contains(nodes.get(i));
            return new CameraMap.Machine(Integer.toString(i), shown ? 0 : Long.MAX_VALUE);
        }).toList();
    }
}
