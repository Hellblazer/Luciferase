/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeedReader;
import com.hellblazer.luciferase.simulation.viz.camera.CameraStream;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;

/**
 * The cameras in a process of their own: it follows a simulation on the same machine through a {@link CameraFeed} and serves
 * the camera page and {@code /ws/camera} to browsers. However many come, and whatever happens to this process, the simulation
 * goes on. Either process can be started first, and either can be started again while the other runs.
 * <p>
 * With the predator/prey demo, both from {@code simulation/}:
 * <pre>
 * mvn exec:java -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo \
 *     -Dpredatorprey.cameraFeed=/tmp/predator-prey.sock -Dpredatorprey.cameraPort=7082
 * mvn exec:java -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.CameraServer \
 *     -Dcamera.feed=/tmp/predator-prey.sock -Dcamera.worldPort=7081
 * </pre>
 * {@code camera.feed} is the simulation's socket file. The port is the first argument or {@code camera.port} (default
 * {@value #DEFAULT_PORT}; 0 picks a free one on {@code 127.0.0.1}). {@code camera.worldPort} is the demo's port, for the button that leads
 * back to its page; without it the button leads nowhere. {@code GET /api/health} tells how many cameras there are, whether
 * there is a simulation, and its last tick that was shown.
 *
 * @author hal.hildebrand
 */
public final class CameraServer implements AutoCloseable {

    public static final int DEFAULT_PORT = 7082;

    private static final Logger log = LoggerFactory.getLogger(CameraServer.class);

    private final CameraStream     stream = new CameraStream();
    private final CameraFeedReader reader;
    private final Javalin          app;

    private CameraServer(int port, Path feed, int worldPort) {
        reader = new CameraFeedReader(feed, stream);
        app = Javalin.create(config -> {
            config.staticFiles.add("/web");
            EphemeralPortBinding.bindLoopbackWhenEphemeral(config, port);
        });
        app.get("/", ctx -> ctx.redirect("/predator-prey-camera.html"));
        app.get("/api/health", ctx -> ctx.json(Map.of("status", "ok", "cameras", stream.size(), "simulation", reader.connected(),
                                                      "tick", reader.tick())));
        app.ws("/ws/camera", stream::configure);
        if (worldPort != 0) {
            redirect(app, "/predator-prey-grid.html", worldPort);
        } else {
            app.get("/predator-prey-grid.html", ctx -> ctx.status(404).result("The camera server was not told where the whole world is shown."));
        }
    }

    /**
     * Serves the cameras of the simulation whose feed is, or will be, at {@code feed}.
     *
     * @param port      0 for a free port on {@code 127.0.0.1} only, or the port to bind on every address
     * @param worldPort the port of this machine that shows the whole world, or 0
     */
    public static CameraServer start(int port, Path feed, int worldPort) {
        var server = new CameraServer(port, feed, worldPort);
        EphemeralPortBinding.requireLoopbackPortFree(port);
        server.app.start(port);
        server.reader.start();
        log.info("Cameras: http://localhost:{}/predator-prey-camera.html", server.port());
        return server;
    }

    /** Sends browsers that ask {@code app} for {@code page} to the same page on another port, under the name they used for this machine. */
    static void redirect(Javalin app, String page, int port) {
        app.get(page, ctx -> {
            var query = ctx.queryString();
            ctx.redirect("http://" + ctx.req().getServerName() + ":" + port + page + (query == null ? "" : "?" + query));
        });
    }

    public int port() {
        return app.port();
    }

    @Override
    public void close() {
        reader.close();
        app.stop();
        stream.stop();
    }

    public static void main(String[] args) throws InterruptedException {
        var feed = System.getProperty("camera.feed");
        if (feed == null) {
            System.err.println("Not starting: camera.feed must name the simulation's socket file");
            System.exit(2);
            return;
        }
        int port = args.length > 0 ? Integer.parseInt(args[0]) : Integer.getInteger("camera.port", DEFAULT_PORT);
        try (var server = start(port, Path.of(feed), Integer.getInteger("camera.worldPort", 0))) {
            Thread.currentThread().join();
        }
    }
}
