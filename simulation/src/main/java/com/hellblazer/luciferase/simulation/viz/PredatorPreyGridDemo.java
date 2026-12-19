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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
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
 * then open {@code http://localhost:7081/predator-prey-grid.html}. The port is the first argument or the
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
        server.publishEntityFrame();
        simulation.addTopologyListener(server.getTopologyEventStream());
        server.setDensityMonitor(simulation.densityMonitor());
        // The page shows what the demo will do with each bubble; the monitor's own states (it knows
        // nothing of base cells or the refinement cap) are not streamed as events either.
        server.setDensityStateProvider(simulation::displayState);
        // After a split or collapse the browser needs the new cell outlines. The event itself has
        // already been streamed (the executor fires it inside execute()), so the page can animate it.
        simulation.setTopologyChangeHook(() -> publishGeometry(simulation, server));
        // One entity frame per tick, built after movement and topology changes are done, so a frame
        // holds every entity once.
        simulation.setTickHook(server::publishEntityFrame);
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
