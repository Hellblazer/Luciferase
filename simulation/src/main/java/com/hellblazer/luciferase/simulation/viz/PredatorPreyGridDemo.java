/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Predator/prey web demo: a {@link PredatorPreyGridSimulation} (live bubble splits and sibling collapses
 * on a partition grid) served to the browser by {@link MultiBubbleVisualizationServer}.
 * <p>
 * Run from {@code simulation/}:
 * <pre>
 * mvn exec:java -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo
 * </pre>
 * then open {@code http://localhost:7081/predator-prey-grid.html}; the counters are at {@code /api/status}. The port is the first argument or the
 * {@code predatorprey.port} system property (default 7081). {@code predatorprey.runSeconds} stops the
 * demo after that many seconds (default: run until interrupted).
 */
public final class PredatorPreyGridDemo {

    private static final Logger log = LoggerFactory.getLogger(PredatorPreyGridDemo.class);

    public static final int DEFAULT_PORT = 7081;

    private PredatorPreyGridDemo() {}

    /** A running demo. Closing it stops the tick thread, the web server and the bubbles. */
    public static final class Running implements AutoCloseable {
        private final PredatorPreyGridSimulation simulation;
        private final MultiBubbleVisualizationServer server;
        private final ScheduledExecutorService ticker;

        private Running(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server,
                        ScheduledExecutorService ticker) {
            this.simulation = simulation;
            this.server = server;
            this.ticker = ticker;
        }

        public PredatorPreyGridSimulation simulation() { return simulation; }

        public int port() { return server.port(); }

        @Override
        public void close() {
            ticker.shutdownNow();
            try {
                ticker.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            server.stop();
            simulation.close();
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0])
                                   : Integer.getInteger("predatorprey.port", DEFAULT_PORT);
        long runSeconds = Long.getLong("predatorprey.runSeconds", 0L);
        try (var demo = start(port, PredatorPreyGridSimulation.Config.defaults())) {
            if (runSeconds > 0) {
                Thread.sleep(runSeconds * 1000L);
            } else {
                Thread.currentThread().join();
            }
        }
    }

    /** Builds the simulation and server, starts serving, and schedules a tick every 50 ms. */
    public static Running start(int port, PredatorPreyGridSimulation.Config config) {
        var simulation = new PredatorPreyGridSimulation(config);
        var server = new MultiBubbleVisualizationServer(port);

        wire(simulation, server);
        server.start();

        log.info("Predator/prey demo: http://localhost:{}/predator-prey-grid.html ({} cells, {} entities)",
                 server.port(), simulation.grid().getBubbleCount(), simulation.probe().accountantTotal());

        var ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "predator-prey-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(() -> {
            try {
                simulation.tick();
            } catch (Throwable t) {
                // An exception would silently cancel the schedule; keep the demo ticking and say why.
                log.error("Tick {} failed", simulation.currentTick(), t);
            }
        }, PredatorPreyGridSimulation.TICK_MS, PredatorPreyGridSimulation.TICK_MS, TimeUnit.MILLISECONDS);
        return new Running(simulation, server, ticker);
    }

    /**
     * Connects a simulation to a server: the world size, topology events, the geometry after each change, one entity
     * frame per tick, and the density states the page shows. Call before {@code server.start()}.
     */
    static void wire(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server) {
        // First, so the geometry message below already carries it: the page sizes its world from it.
        server.setWorldSize(simulation.config().worldSize());
        publishGeometry(simulation, server);
        simulation.addTopologyListener(server.getTopologyEventStream());
        server.setDensityMonitor(simulation.densityMonitor());
        // The page shows what the demo will do with each bubble; the monitor's own states (it knows
        // nothing of base cells or the refinement cap) are not streamed as events either.
        server.setDensityStateProvider(simulation::displayState);
        // After a split or collapse the browser needs the new cell outlines. The event itself has
        // already been streamed (the executor fires it inside execute()), so the page can animate it.
        simulation.setTopologyChangeHook(() -> publishGeometry(simulation, server));
        // One entity frame and one status per tick, built on the tick thread after movement and topology changes are done,
        // so a frame holds every entity once and every box and counter is read between ticks. Boxes lag the apply
        // phase by one tick, except a leaf made by this tick's topology phase, which the simulation has snapshotted.
        var status = new Status();
        server.publishEntityFrame(simulation.currentTick());
        server.publishStatus(status.build(simulation));
        simulation.setTickHook(() -> {
            server.publishEntityFrame(simulation.currentTick());
            server.publishStatus(status.build(simulation));
        });
    }

    /**
     * Builds the demo's status ({@code GET /api/status}) after each tick, on the tick thread. It remembers the refusal
     * counts of the previous status to give the change since it, so it must be asked once per tick.
     * <p>
     * Per leaf: {@code ghostsHeld} and {@code ghostsSent} (of the last tick), {@code splitsRefusedByClearance} (over the
     * leaf's life) and {@code splitsRefusedByClearanceThisTick}, {@code entities} (held now), {@code entityBoxEmpty}
     * and {@code entityBoxVolume} (the volume of {@code entityBox()}, 0 when it is empty or flat). The box is the
     * snapshot's, so it lags the entities by the moves of the tick's apply phase.
     * <p>
     * For the run: {@code tick}, {@code topologyCheckInterval}, {@code rMax}, {@code movesRefusedNonFinite},
     * {@code slackBeyondClearance}, {@code advertsFromNonCandidates}, and {@code splitsRefusedByClearance} with its
     * {@code total}, {@code thisTick} and {@code unit}. The unit of that count is a leaf-check, not a split: a crowded
     * leaf that cannot split adds 1 at every topology check, so the total depends on {@code topologyCheckInterval}.
     * The simulation's {@code splitsFailed()} leaves refusals out; {@code TopologyMetrics}' failed-split total has them in.
     */
    static final class Status {
        private long totalBefore;
        private Map<UUID, Long> perLeafBefore = Map.of();

        Map<String, Object> build(PredatorPreyGridSimulation simulation) {
            var leaves = new ArrayList<Map<String, Object>>();
            var perLeafNow = new HashMap<UUID, Long>();
            for (var bubble : simulation.grid().getAllBubbles()) {
                var id = bubble.id();
                var box = bubble.entityBox();
                long refused = simulation.splitsRefusedByClearance(id);
                perLeafNow.put(id, refused);
                var leaf = new LinkedHashMap<String, Object>();
                leaf.put("id", id.toString());
                leaf.put("entities", bubble.entityCount());
                leaf.put("ghostsHeld", simulation.ghostsHeld(id));
                leaf.put("ghostsSent", simulation.ghostsSent(id));
                leaf.put("splitsRefusedByClearance", refused);
                leaf.put("splitsRefusedByClearanceThisTick", refused - perLeafBefore.getOrDefault(id, 0L));
                leaf.put("entityBoxEmpty", box.empty());
                leaf.put("entityBoxVolume", volume(box));
                leaves.add(leaf);
            }
            long total = simulation.splitsRefusedByClearance();
            var refusals = new LinkedHashMap<String, Object>();
            refusals.put("total", total);
            refusals.put("thisTick", total - totalBefore);
            refusals.put("unit", "leaf-checks: one for each leaf that cannot be split, at each topology check (every "
                                 + simulation.config().topologyCheckInterval() + " ticks)");
            totalBefore = total;
            perLeafBefore = perLeafNow;

            var status = new LinkedHashMap<String, Object>();
            status.put("tick", simulation.currentTick());
            status.put("topologyCheckInterval", simulation.config().topologyCheckInterval());
            status.put("rMax", simulation.maxSensingRadius());
            status.put("movesRefusedNonFinite", simulation.movesRefusedNonFinite());
            status.put("slackBeyondClearance", simulation.slackBeyondClearance());
            status.put("advertsFromNonCandidates", simulation.advertsFromNonCandidates());
            status.put("splitsRefusedByClearance", refusals);
            status.put("bubbles", leaves);
            return status;
        }

        private static double volume(EntityBox box) {
            if (box.empty()) {
                return 0.0;
            }
            var min = box.min();
            var max = box.max();
            return (double) (max.x - min.x) * (max.y - min.y) * (max.z - min.z);
        }
    }

    /** Sends the server each leaf's tetrahedron (raw Tetree coordinates), type and inscribed-sphere data. */
    static void publishGeometry(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server) {
        var grid = simulation.grid();
        var vertices = new HashMap<UUID, Point3f[]>();
        var types = new HashMap<UUID, Byte>();
        var spheres = new HashMap<UUID, Map<String, Object>>();

        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var tet = Tet.tetrahedron(entry.getKey());
            var coords = tet.coordinates();
            var id = entry.getValue().id();

            var corners = new Point3f[4];
            float cx = 0, cy = 0, cz = 0;
            for (int i = 0; i < 4; i++) {
                corners[i] = new Point3f(coords[i].x, coords[i].y, coords[i].z);
                cx += coords[i].x;
                cy += coords[i].y;
                cz += coords[i].z;
            }
            float edgeSum = 0;
            for (int i = 0; i < 4; i++) {
                for (int j = i + 1; j < 4; j++) {
                    edgeSum += corners[i].distance(corners[j]);
                }
            }
            vertices.put(id, corners);
            types.put(id, tet.type());
            var sphere = new HashMap<String, Object>();
            sphere.put("center", new Point3f(cx / 4, cy / 4, cz / 4));
            sphere.put("radius", edgeSum / 24.0f);
            spheres.put(id, sphere);
        }

        server.publishTopology(new ArrayList<>(grid.getBubblesWithKeys().values()), vertices, types, spheres);
        log.info("Published geometry for {} cells", vertices.size());
    }
}
