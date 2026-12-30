/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import com.hellblazer.luciferase.simulation.persistence.WorldSaveFiles;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Predator/prey web demo: a {@link PredatorPreyGridSimulation} (live bubble splits and sibling collapses
 * on a partition grid) served to the browser by {@link MultiBubbleVisualizationServer}.
 * <p>
 * Run from {@code simulation/}:
 * <pre>
 * mvn exec:java -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo
 * </pre>
 * then open {@code http://localhost:7081/predator-prey-grid.html}; the counters are at {@code /api/status}. The port is the first argument or the
 * {@code predatorprey.port} system property (default 7081); 0 picks a free port and listens on {@code 127.0.0.1} only, so the page
 * opens from this machine only, and a chosen port that another process already holds on {@code 127.0.0.1} is refused. {@code predatorprey.runSeconds} stops the
 * demo after that many seconds (default: run until interrupted). {@code predatorprey.speed} is the playback speed (default
 * {@value #DEFAULT_SPEED}, above 0 and at most {@value #MAX_SPEED}): the demo runs that many 50 ms simulation steps per 50 ms of
 * wall-clock time. It changes how often a tick runs and nothing a tick computes, so a run's trajectories are the same at every
 * speed. The page is sent one entity frame for each {@code round(speed)} ticks (every tick below 1.5): 20 frames a second at a
 * whole-number speed, 15 to 30 at others from 1 up, and {@code 20 * speed} below 1. It draws entities between frames. When
 * ticks take longer than their share of the wall clock, the demo plays as fast as it can, logs it, and reports the speed
 * reached as {@code playback} in the status.
 * <p>
 * {@code predatorprey.save} names a folder that the world is saved in when the demo stops, by {@code runSeconds} or by an
 * interrupt; one that holds a saved world already is refused at the start. {@code predatorprey.load} names a folder with a saved
 * world to go on from. The settings are then the saved ones, so {@code ppgrid.*} properties are refused beside it.
 * <p>
 * {@code predatorprey.cameraFeed} names a socket file at which a {@link CameraServer}, a process of its own, can follow the
 * animals. {@code predatorprey.cameraPort} is that server's port: the camera page is then opened there and not here.
 * <p>
 * <b>The run is set with {@code ppgrid.*} system properties</b> (Luciferase-rfxk9.12), for example
 * {@code mvn exec:java -Dexec.mainClass=... -Dppgrid.world=1024 -Dppgrid.prey=4000}. Each defaults to the value of
 * {@link PredatorPreyGridSimulation.Config#defaults()}. A bad value, or a {@code ppgrid.} name that is not in this list, stops the
 * demo before it starts with a message that names the property and the value (exit status 2).
 * <table>
 *   <caption>The ppgrid properties</caption>
 *   <tr><th>property</th><th>meaning</th></tr>
 *   <tr><td>{@code ppgrid.world}</td><td>edge of the world cube: a power of two, 256 or more: below 256 a cell cannot split (a leaf must be wider than R_max times the square
 *       root of 3 after a split), so it is refused at start-up</td></tr>
 *   <tr><td>{@code ppgrid.prey}</td><td>prey in all, grouped and scattered, 0 to {@value PredatorPreyGridSimulation.Config#MAX_PREY}</td></tr>
 *   <tr><td>{@code ppgrid.predators}</td><td>predators, scattered uniformly, 0 to {@value PredatorPreyGridSimulation.Config#MAX_PREDATORS}</td></tr>
 *   <tr><td>{@code ppgrid.groups}</td><td>prey groups, 0 to {@value PredatorPreyGridSimulation.Config#MAX_GROUPS}</td></tr>
 *   <tr><td>{@code ppgrid.groupShare}</td><td>fraction of the prey spawned in groups, 0 to 1; the rest are scattered uniformly. Refused with {@code ppgrid.groups=0}, and when
 *       it leaves a group empty (use {@code ppgrid.groups=0} for no groups)</td></tr>
 *   <tr><td>{@code ppgrid.spread}</td><td>spread of a group along each axis, as a fraction of the world edge, above 0 and at most
 *       {@value PredatorPreyGridSimulation.Config#MAX_GROUP_SPREAD}; checked when given or when there are groups</td></tr>
 *   <tr><td>{@code ppgrid.split}</td><td>a leaf holding more entities than this is split</td></tr>
 *   <tr><td>{@code ppgrid.collapse}</td><td>8 sibling leaves holding fewer entities than this in total collapse; below {@code ppgrid.split}</td></tr>
 *   <tr><td>{@code ppgrid.checkInterval}</td><td>ticks between topology checks</td></tr>
 *   <tr><td>{@code ppgrid.minAge}</td><td>ticks a new leaf set cannot collapse and a collapsed leaf cannot split</td></tr>
 *   <tr><td>{@code ppgrid.seed}</td><td>the seed of every random source</td></tr>
 * </table>
 */
public final class PredatorPreyGridDemo {

    private static final Logger log = LoggerFactory.getLogger(PredatorPreyGridDemo.class);

    public static final int DEFAULT_PORT = 7081;

    /**
     * Simulation steps per 50 ms of wall-clock time when {@code predatorprey.speed} is not given. At 2 a tick has 25 ms.
     * Measured on the development machine on 2026-12-21 with the default configuration at speed 3 for ten minutes (thirty
     * simulated minutes): the mean tick rose from 8.8 ms in the first minute to 17 to 18 ms in the last four, with a 99th
     * percentile of 20 to 23 ms, so 3 holds for about six minutes and then falls behind its 16.7 ms period. Nothing was run at 2: those figures fit its
     * 25 ms. The 22 to 29 ms plateau that {@link PredatorPreyGridSimulation.Config#defaults()} records was measured under
     * heavier load; at that cost 2 falls behind as well, and the demo then says so (see {@link TickPacer}).
     */
    public static final double DEFAULT_SPEED = 2.0;

    /** The highest {@code predatorprey.speed} accepted. */
    public static final double MAX_SPEED = 16.0;

    private PredatorPreyGridDemo() {}

    /** A running demo. Closing it stops the tick thread, the web server and the bubbles. */
    public static final class Running implements AutoCloseable {
        private final PredatorPreyGridSimulation simulation;
        private final MultiBubbleVisualizationServer server;
        private final Thread ticker;
        private final AtomicBoolean stopped;
        private final CameraFeed feed;
        private Path saveTo;
        private boolean closed;

        private Running(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server, Thread ticker,
                        AtomicBoolean stopped, CameraFeed feed) {
            this.simulation = simulation;
            this.server = server;
            this.ticker = ticker;
            this.stopped = stopped;
            this.feed = feed;
        }

        public PredatorPreyGridSimulation simulation() { return simulation; }

        public int port() { return server.port(); }

        /** Has {@link #close()} save the world in {@code folder}. */
        synchronized void saveOnClose(Path folder) { saveTo = folder; }

        /** Stops the demo, once. A second caller waits until the first is done, the save included. */
        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            stopped.set(true);
            ticker.interrupt();
            try {
                ticker.join(5000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            server.stop();
            if (feed != null) {
                feed.close();
            }
            if (saveTo != null) {
                save();
            }
            simulation.close();
        }

        private void save() {
            if (ticker.isAlive()) {
                log.error("The world is not saved: tick {} has not ended", simulation.currentTick());
                return;
            }
            try {
                simulation.save(saveTo);
                log.info("Saved the world at tick {} in {}", simulation.currentTick(), saveTo);
            } catch (IOException | RuntimeException failed) {
                log.error("The world could not be saved in {}", saveTo, failed);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0])
                                   : Integer.getInteger("predatorprey.port", DEFAULT_PORT);
        long runSeconds = Long.getLong("predatorprey.runSeconds", 0L);
        PredatorPreyGridSimulation simulation;
        Path saveTo;
        double speed;
        Cameras cameras;
        try {
            var properties = systemProperties();
            speed = speedFrom(properties);
            cameras = camerasFrom(properties);
            saveTo = saveFolderFrom(properties);
            simulation = simulationFrom(properties);
        } catch (IllegalArgumentException | IOException refused) {
            log.error("Not starting: {}", refused.getMessage());
            System.err.println("Not starting: " + refused.getMessage());
            System.exit(2);
            return;
        }
        try (var demo = start(port, simulation, speed, cameras)) {
            if (saveTo != null) {
                demo.saveOnClose(saveTo);
                // An interrupt ends the JVM without closing the demo.
                Runtime.getRuntime().addShutdownHook(new Thread(demo::close, "predator-prey-save"));
            }
            if (runSeconds > 0) {
                Thread.sleep(runSeconds * 1000L);
            } else {
                Thread.currentThread().join();
            }
        }
    }

    /**
     * The world of {@code properties}: the one saved in the folder {@code predatorprey.load}, or without that a new one with
     * {@link #configFrom}'s configuration.
     *
     * @throws IOException              the folder holds no save, or one that cannot be read or run
     * @throws IllegalArgumentException a {@code ppgrid.*} property is bad, or is set beside {@code predatorprey.load}
     */
    static PredatorPreyGridSimulation simulationFrom(Map<String, String> properties) throws IOException {
        var folder = properties.get("predatorprey.load");
        if (folder == null) {
            return new PredatorPreyGridSimulation(configFrom(properties));
        }
        for (var name : properties.keySet()) {
            if (name.startsWith("ppgrid.")) {
                throw new IllegalArgumentException(name + " is set beside predatorprey.load; a loaded world keeps its own settings");
            }
        }
        return PredatorPreyGridSimulation.load(Path.of(folder));
    }

    /**
     * The folder of {@code predatorprey.save}, made if need be, or null when the property is absent. One that cannot be made or
     * holds a saved world is refused now, not when the demo stops and the world would be lost.
     */
    static Path saveFolderFrom(Map<String, String> properties) throws IOException {
        var folder = properties.get("predatorprey.save");
        if (folder == null) {
            return null;
        }
        var path = Path.of(folder);
        if (WorldSaveFiles.exists(path)) {
            throw new IllegalArgumentException("predatorprey.save='" + folder + "' holds a saved world already; name another folder");
        }
        return Files.createDirectories(path);
    }

    /**
     * Where the cameras are when they are not in this process.
     *
     * @param feed the socket file a {@link CameraServer} follows the animals at, or null for none
     * @param port the camera server's port, or 0 to keep the camera page here
     */
    record Cameras(Path feed, int port) {
        static final Cameras HERE = new Cameras(null, 0);
    }

    /** The cameras of {@code predatorprey.cameraFeed} and {@code predatorprey.cameraPort}, both optional; a port needs a feed. */
    static Cameras camerasFrom(Map<String, String> properties) {
        var feed = properties.get("predatorprey.cameraFeed");
        int port = intOf(properties, "predatorprey.cameraPort", 0);
        if (port < 0 || port > 65535) {
            throw bad("predatorprey.cameraPort", properties, "a port");
        }
        if (port != 0 && feed == null) {
            throw new IllegalArgumentException("predatorprey.cameraPort is set without predatorprey.cameraFeed, so the camera server would have nothing to show");
        }
        return new Cameras(feed == null ? null : Path.of(feed), port);
    }

    private static Map<String, String> systemProperties() {
        var all = new HashMap<String, String>();
        for (var name : System.getProperties().stringPropertyNames()) {
            all.put(name, System.getProperty(name));
        }
        return all;
    }

    /**
     * The playback speed: {@code predatorprey.speed} of {@code properties}, or {@link #DEFAULT_SPEED} when it is absent. A value
     * that does not parse, is not finite, is 0 or less, or is above {@link #MAX_SPEED} is refused with an
     * {@link IllegalArgumentException} that names the property and quotes the value.
     */
    static double speedFrom(Map<String, String> properties) {
        var raw = properties.get("predatorprey.speed");
        if (raw == null) {
            return DEFAULT_SPEED;
        }
        double speed;
        try {
            speed = Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            speed = Double.NaN;
        }
        if (!(speed > 0.0 && speed <= MAX_SPEED)) {
            throw new IllegalArgumentException("predatorprey.speed='" + raw + "' is not a number above 0 and at most " + MAX_SPEED);
        }
        return speed;
    }

    /** Nanoseconds between ticks at {@code speed}: one 50 ms step every {@code 50 / speed} ms. */
    static long tickPeriodNanos(double speed) {
        return Math.max(1L, Math.round(PredatorPreyGridSimulation.TICK_MS * 1_000_000.0 / speed));
    }

    /** Ticks per entity frame at {@code speed}: {@code round(speed)}, and 1 at the least, which is 20 frames a second at a whole-number speed. */
    static int frameStride(double speed) {
        return (int) Math.max(1L, Math.round(speed));
    }

    /** The {@code ppgrid.*} property names {@link #configFrom} reads. */
    static final java.util.List<String> PROPERTIES = java.util.List.of("ppgrid.seed", "ppgrid.world", "ppgrid.prey", "ppgrid.predators",
                                                                      "ppgrid.groups", "ppgrid.groupShare", "ppgrid.spread",
                                                                      "ppgrid.split", "ppgrid.collapse", "ppgrid.checkInterval",
                                                                      "ppgrid.minAge");

    /**
     * The run's configuration: {@link PredatorPreyGridSimulation.Config#defaults()} with each {@code ppgrid.*} entry of
     * {@code properties} applied. Entries whose name does not start with {@code ppgrid.} are ignored; a {@code ppgrid.} name
     * that is not in {@link #PROPERTIES}, a value that does not parse, and a value out of its range are refused with an
     * {@link IllegalArgumentException} whose message starts with the property's name and quotes the value
     * ({@code ppgrid.collapse} against {@code ppgrid.split}, {@code ppgrid.groupShare} with {@code ppgrid.groups=0} and a group left empty name
     * the properties involved). A world below 256, where no cell can split, is refused here. The refinement depth is not settable: it is 1.
     * <p>
     * {@code ppgrid.prey} is the total of grouped and scattered prey. {@code ppgrid.groupShare} of it is spread over the groups, each
     * getting the same whole number, and the rest are scattered. With neither given, the default's own counts result.
     */
    static PredatorPreyGridSimulation.Config configFrom(Map<String, String> properties) {
        for (var name : properties.keySet()) {
            if (name.startsWith("ppgrid.") && !PROPERTIES.contains(name)) {
                throw new IllegalArgumentException("unknown property " + name + "; the ppgrid properties are " + PROPERTIES);
            }
        }
        var d = PredatorPreyGridSimulation.Config.defaults();
        long seed = longOf(properties, "ppgrid.seed", d.seed());
        float world = floatOf(properties, "ppgrid.world", d.worldSize());
        int defaultPrey = d.groupCount() * d.preyPerGroup() + d.scatteredPrey();
        int prey = intOf(properties, "ppgrid.prey", defaultPrey);
        int predators = intOf(properties, "ppgrid.predators", d.predators());
        int groups = intOf(properties, "ppgrid.groups", d.groupCount());
        double defaultShare = defaultPrey == 0 ? 0.0 : (double) (d.groupCount() * d.preyPerGroup()) / defaultPrey;
        double share = doubleOf(properties, "ppgrid.groupShare", defaultShare);
        float spread = floatOf(properties, "ppgrid.spread", d.groupSpread());
        int split = intOf(properties, "ppgrid.split", d.splitThreshold());
        int collapse = intOf(properties, "ppgrid.collapse", d.collapseThreshold());
        int interval = intOf(properties, "ppgrid.checkInterval", d.topologyCheckInterval());
        int minAge = intOf(properties, "ppgrid.minAge", d.minAgeTicks());

        if (!PredatorPreyGridSimulation.isLevelCubeEdge(world)
        || !PredatorPreyGridSimulation.cellsCanSplit(world, d.maxRefinementLevels())) {
            throw bad("ppgrid.world", properties, "a power of two of 256 or more (below that a cell cannot split and keep R_max clear of its leaf)");
        }
        if (prey < 0 || prey > PredatorPreyGridSimulation.Config.MAX_PREY) {
            throw bad("ppgrid.prey", properties, "a count from 0 to " + PredatorPreyGridSimulation.Config.MAX_PREY);
        }
        if (predators < 0 || predators > PredatorPreyGridSimulation.Config.MAX_PREDATORS) {
            throw bad("ppgrid.predators", properties, "a count from 0 to " + PredatorPreyGridSimulation.Config.MAX_PREDATORS);
        }
        if (groups < 0 || groups > PredatorPreyGridSimulation.Config.MAX_GROUPS) {
            throw bad("ppgrid.groups", properties, "a count from 0 to " + PredatorPreyGridSimulation.Config.MAX_GROUPS);
        }
        if (!(share >= 0.0 && share <= 1.0)) {
            throw bad("ppgrid.groupShare", properties, "a fraction from 0 to 1");
        }
        if (properties.containsKey("ppgrid.groupShare") && groups == 0) {
            throw new IllegalArgumentException("ppgrid.groupShare is set (to '" + properties.get("ppgrid.groupShare")
                                               + "') but ppgrid.groups is 0, so no prey are grouped; drop ppgrid.groupShare or set ppgrid.groups above 0");
        }
        if (properties.containsKey("ppgrid.spread") || groups > 0) {
            if (!(spread > 0f && spread <= PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD)) {
                throw bad("ppgrid.spread", properties, "a fraction of the world edge above 0 and at most "
                                                       + PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD);
            }
        }
        if (split < 1) {
            throw bad("ppgrid.split", properties, "a count of 1 or more");
        }
        if (collapse < 0) {
            throw bad("ppgrid.collapse", properties, "a count of 0 or more");
        }
        if (collapse >= split) {
            throw new IllegalArgumentException("ppgrid.collapse (" + collapse + ") must be below ppgrid.split (" + split + ")");
        }
        if (interval < 1) {
            throw bad("ppgrid.checkInterval", properties, "a count of 1 or more");
        }
        if (minAge < 0) {
            throw bad("ppgrid.minAge", properties, "a count of 0 or more");
        }
        int perGroup = groups == 0 ? 0 : (int) Math.floor(prey * share / groups + 1e-9);
        if (groups > 0 && perGroup == 0) {
            throw new IllegalArgumentException("ppgrid.groups is " + groups + " but ppgrid.prey " + prey + " at ppgrid.groupShare " + share
                                               + " puts no prey in a group; raise ppgrid.prey or ppgrid.groupShare, or set ppgrid.groups=0");
        }
        int scattered = prey - groups * perGroup;
        return new PredatorPreyGridSimulation.Config(seed, world, groups, perGroup, spread, scattered, predators, split, collapse,
                                                     interval, minAge, d.maxRefinementLevels());
    }

    private static IllegalArgumentException bad(String name, Map<String, String> properties, String expected) {
        return new IllegalArgumentException(name + " must be " + expected + ", got '" + properties.get(name) + "'");
    }

    private static int intOf(Map<String, String> properties, String name, int fallback) {
        var raw = properties.get(name);
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw bad(name, properties, "a whole number");
        }
    }

    private static long longOf(Map<String, String> properties, String name, long fallback) {
        var raw = properties.get(name);
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw bad(name, properties, "a whole number");
        }
    }

    private static double doubleOf(Map<String, String> properties, String name, double fallback) {
        var raw = properties.get(name);
        if (raw == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            throw bad(name, properties, "a number");
        }
    }

    private static float floatOf(Map<String, String> properties, String name, float fallback) {
        var raw = properties.get(name);
        if (raw == null) {
            return fallback;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            throw bad(name, properties, "a number");
        }
    }

    /** Builds the simulation and server, starts serving, and schedules a tick every 50 ms (speed 1). */
    public static Running start(int port, PredatorPreyGridSimulation.Config config) {
        return start(port, config, 1.0);
    }

    /**
     * Builds the simulation and server, starts serving, and schedules a tick every {@code 50 / speed} ms. {@code speed} is
     * above 0 and at most {@link #MAX_SPEED}.
     */
    public static Running start(int port, PredatorPreyGridSimulation.Config config, double speed) {
        checkSpeed(speed);
        return start(port, new PredatorPreyGridSimulation(config), speed);
    }

    private static void checkSpeed(double speed) {
        if (!(speed > 0.0 && speed <= MAX_SPEED)) {
            throw new IllegalArgumentException("speed " + speed + " is not above 0 and at most " + MAX_SPEED);
        }
    }

    /** Like {@link #start(int, PredatorPreyGridSimulation.Config, double)}, going on with {@code simulation}. */
    static Running start(int port, PredatorPreyGridSimulation simulation, double speed) {
        return start(port, simulation, speed, Cameras.HERE);
    }

    static Running start(int port, PredatorPreyGridSimulation simulation, double speed, Cameras cameras) {
        checkSpeed(speed);
        var config = simulation.config();
        var server = new MultiBubbleVisualizationServer(port);
        if (cameras.port() != 0) {
            server.redirectCameraPage(cameras.port());
        }
        CameraFeed feed;
        try {
            feed = cameras.feed() == null ? null : CameraFeed.open(cameras.feed(), config.worldSize());
        } catch (IOException refused) {
            throw new UncheckedIOException("No camera feed at " + cameras.feed() + ": " + refused.getMessage(), refused);
        }

        var pacer = new TickPacer(tickPeriodNanos(speed), PredatorPreyGridSimulation.TICK_MS * 1_000_000L);
        wire(simulation, server, frameStride(speed), () -> playback(pacer), feed);
        try {
            server.start();
        } catch (RuntimeException e) {
            if (feed != null) {
                feed.close();
            }
            throw e;
        }

        log.info("Predator/prey demo: http://localhost:{}/predator-prey-grid.html (tick {}, world {}, {} cells, {} entities; spawned {} prey in {} groups of {} "
                 + "and {} scattered, {} predators; split above {}, collapse below {}, check every {} ticks; seed {})",
                 server.port(), simulation.currentTick(), config.worldSize(), simulation.grid().getBubbleCount(), simulation.probe().accountantTotal(),
                 config.groupCount() * config.preyPerGroup() + config.scatteredPrey(), config.groupCount(), config.preyPerGroup(),
                 config.scatteredPrey(), config.predators(), config.splitThreshold(), config.collapseThreshold(),
                 config.topologyCheckInterval(), config.seed());
        log.info("Playback speed {}: a tick every {} ms when the machine keeps up, an entity frame every {} tick(s)", speed,
                 tickPeriodNanos(speed) / 1e6, frameStride(speed));

        var stopped = new AtomicBoolean();
        var clock = Clock.system();
        var ticker = new Thread(() -> {
            boolean saidBehind = false;
            long failures = 0;
            while (!stopped.get()) {
                long wait = pacer.waitNanos(clock.nanoTime());
                if (wait > 0) {
                    LockSupport.parkNanos(wait);
                    continue;
                }
                try {
                    simulation.tick();
                } catch (Throwable t) {
                    // Keep the demo ticking and say why: the first failure, then every thousandth, with a count.
                    if (failures++ % 1000 == 0) {
                        log.error("Tick {} failed ({} failed tick(s) so far)", simulation.currentTick(), failures, t);
                    }
                }
                if (pacer.ticked(clock.nanoTime()) && pacer.behind() != saidBehind) {
                    saidBehind = pacer.behind();
                    if (saidBehind) {
                        log.warn("Playback is behind: speed {} asked for, {} reached at tick {} (ticks take longer than their {} ms); "
                                 + "the status reports it as playback.reachedSpeed", speed, String.format(java.util.Locale.ROOT, "%.2f", pacer.reachedSpeed()),
                                 simulation.currentTick(), tickPeriodNanos(speed) / 1e6);
                    } else {
                        log.info("Playback is back at speed {} at tick {}", speed, simulation.currentTick());
                    }
                }
            }
        }, "predator-prey-ticker");
        ticker.setDaemon(true);
        ticker.start();
        return new Running(simulation, server, ticker, stopped, feed);
    }

    /**
     * The status's {@code playback} entry: {@code speed} asked for, {@code reachedSpeed} over the last
     * {@link TickPacer#WINDOW_NANOS} (absent until a window has closed), {@code behind}, and {@code periodsGivenUp}, the tick
     * periods of lateness that were not made up.
     */
    static Map<String, Object> playback(TickPacer pacer) {
        var playback = new LinkedHashMap<String, Object>();
        playback.put("speed", pacer.speed());
        if (!Double.isNaN(pacer.reachedSpeed())) {
            playback.put("reachedSpeed", pacer.reachedSpeed());
        }
        playback.put("behind", pacer.behind());
        playback.put("periodsGivenUp", pacer.periodsGivenUp());
        return playback;
    }

    /**
     * Connects a simulation to a server: the world size, topology events, the geometry after each change, one entity
     * frame per tick, and the density states the page shows. Call before {@code server.start()}.
     */
    static void wire(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server) {
        wire(simulation, server, 1);
    }

    /**
     * Like {@link #wire(PredatorPreyGridSimulation, MultiBubbleVisualizationServer)}, with one entity frame for each
     * {@code frameStride} ticks (the ticks whose number is a multiple of it) and a status every tick.
     */
    static void wire(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server, int frameStride) {
        wire(simulation, server, frameStride, null);
    }

    /** Like {@link #wire(PredatorPreyGridSimulation, MultiBubbleVisualizationServer, int, Supplier, CameraFeed)} without a feed. */
    static void wire(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server, int frameStride,
                     Supplier<Map<String, Object>> playback) {
        wire(simulation, server, frameStride, playback, null);
    }

    /**
     * Like {@link #wire(PredatorPreyGridSimulation, MultiBubbleVisualizationServer, int)}; when {@code playback} is not null,
     * each tick's status carries what it returns as {@code "playback"}. It is called on the tick thread. {@code feed}, when not
     * null, gets the same frames as the cameras of {@code server}.
     */
    static void wire(PredatorPreyGridSimulation simulation, MultiBubbleVisualizationServer server, int frameStride,
                     Supplier<Map<String, Object>> playback, CameraFeed feed) {
        if (frameStride < 1) {
            throw new IllegalArgumentException("frameStride " + frameStride + " is below 1");
        }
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
            if (simulation.currentTick() % frameStride == 0) {
                server.publishEntityFrame(simulation.currentTick());
                boolean fed = feed != null && feed.wanted();
                if (fed || server.cameraStream().size() > 0) {
                    var frame = CameraFrame.ofBubbles(simulation.currentTick(), simulation.grid().getAllBubbles());
                    server.cameraStream().publish(frame);
                    if (fed) {
                        feed.publish(frame);
                    }
                }
            }
            var built = status.build(simulation);
            if (playback != null) {
                built.put("playback", playback.get());
            }
            server.publishStatus(built);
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
     * For the run: {@code prey} and {@code hunters} now held, {@code catches}, {@code births} and {@code starved} so far,
     * {@code tick}, {@code topologyCheckInterval}, {@code rMax}, {@code movesRefusedNonFinite},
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
            status.put("prey", simulation.preyCount());
            status.put("hunters", simulation.hunterCount());
            status.put("catches", simulation.catches());
            status.put("births", simulation.births());
            status.put("starved", simulation.starved());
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
