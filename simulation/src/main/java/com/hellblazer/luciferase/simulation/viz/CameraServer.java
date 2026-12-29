/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.viz.camera.CameraDoor;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeedReader;
import com.hellblazer.luciferase.simulation.viz.camera.CameraStream;
import com.hellblazer.luciferase.simulation.viz.camera.CameraTickets;
import com.hellblazer.luciferase.simulation.viz.camera.CameraWorld;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
 * there is a simulation, its last tick that was shown, and how many camera servers of other machines are connected.
 * <p>
 * <b>A world on several machines</b> has a camera server on each. {@code camera.peers} lists where they listen for each
 * other, {@code host:port} with commas between, the same list everywhere. {@code camera.areaPort} is the port this one
 * listens at, and {@code camera.areaHost} the address of this machine it binds (default {@code 127.0.0.1}). Whoever reaches
 * that port sees the whole world without being asked who it is, so it belongs on a private network. {@code camera.address} is where
 * browsers find this server, as in {@code wss://one.example.org}: browsers go from one server to the next as their cameras do.
 * <p>
 * <b>Who may watch.</b> Everyone who reaches the port, unless told otherwise. {@code camera.maxViewers} is how many browsers
 * may be connected at once, and {@code camera.maxPerAddress} how many from one address. Behind reverse proxies,
 * {@code camera.trustedProxies} lists their addresses with commas between; without it all browsers seem to come from the
 * proxy's. {@code camera.ticketKey} names a file with a secret text of at least 32 characters, the same for every camera
 * server of the world: only browsers with a ticket made from it are then let in ({@link CameraTickets#main}). The page
 * takes its ticket from the end of its address, {@code #ticket=...}, which browsers do not send to a web server.
 *
 * @author hal.hildebrand
 */
public final class CameraServer implements AutoCloseable {

    public static final int DEFAULT_PORT = 7082;

    private static final Logger log = LoggerFactory.getLogger(CameraServer.class);

    private final CameraStream     stream;
    private final CameraWorld      world;
    private final CameraFeedReader reader;
    private final Javalin          app;

    /**
     * The camera servers of the other machines.
     *
     * @param listener where they connect to this one; closed with the server
     * @param address  where browsers find this one, or an empty string: they are then not sent here
     * @param at       where the others listen. This one may be among them
     */
    public record Others(ServerSocket listener, String address, List<InetSocketAddress> at) {
        static final Others NONE = new Others(null, "", List.of());
    }

    private CameraServer(int port, Path feed, int worldPort, Others others, CameraDoor door) {
        stream = new CameraStream(door);
        world = new CameraWorld(stream, others.listener(), others.address(), others.at(), Clock.system());
        reader = new CameraFeedReader(feed, world);
        app = Javalin.create(config -> {
            config.staticFiles.add("/web");
            EphemeralPortBinding.bindLoopbackWhenEphemeral(config, port);
        });
        app.get("/", ctx -> ctx.redirect("/predator-prey-camera.html"));
        app.get("/api/health", ctx -> ctx.json(Map.of("status", "ok", "cameras", stream.size(), "simulation", reader.connected(),
                                                      "tick", reader.tick(), "others", others())));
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
        return start(port, feed, worldPort, Others.NONE, CameraDoor.open());
    }

    /** Like {@link #start(int, Path, int)}, for a world on several machines. */
    public static CameraServer start(int port, Path feed, int worldPort, Others others) {
        return start(port, feed, worldPort, others, CameraDoor.open());
    }

    /** Like {@link #start(int, Path, int, Others)}, for those browsers that {@code door} lets in. */
    public static CameraServer start(int port, Path feed, int worldPort, Others others, CameraDoor door) {
        EphemeralPortBinding.requireLoopbackPortFree(port);
        var server = new CameraServer(port, feed, worldPort, others, door);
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

    /** How many camera servers of other machines are connected. */
    public int others() {
        return world.others();
    }

    public int port() {
        return app.port();
    }

    @Override
    public void close() {
        reader.close();
        world.close();
        app.stop();
        stream.stop();
    }

    /** The others that the properties name, or none. */
    static Others othersFrom(Map<String, String> properties) throws IOException {
        var peers = properties.get("camera.peers");
        var areaPort = properties.get("camera.areaPort");
        if (peers == null && areaPort == null) {
            return Others.NONE;
        }
        if (peers == null || areaPort == null) {
            throw new IllegalArgumentException("camera.peers and camera.areaPort need each other");
        }
        var at = Arrays.stream(peers.split(",")).map(String::strip).map(peer -> {
            int colon = peer.lastIndexOf(':');
            if (colon < 1) {
                throw new IllegalArgumentException("camera.peers: no host:port in \"" + peer + "\"");
            }
            return InetSocketAddress.createUnresolved(peer.substring(0, colon), portOf("camera.peers", peer.substring(colon + 1)));
        }).toList();
        int port = portOf("camera.areaPort", areaPort);
        var address = properties.getOrDefault("camera.address", "");
        if (!address.isEmpty() && !address.matches("wss?://[^/?#]+")) {
            throw new IllegalArgumentException("camera.address: \"" + address + "\" is not like wss://one.example.org");
        }
        return new Others(new ServerSocket(port, 50, InetAddress.getByName(properties.getOrDefault("camera.areaHost", "127.0.0.1"))), address, at);
    }

    /** Lets in whom the properties say, or everyone. */
    static CameraDoor doorFrom(Map<String, String> properties, Clock clock) throws IOException {
        var key = properties.get("camera.ticketKey");
        var proxies = properties.get("camera.trustedProxies");
        return new CameraDoor(mostOf(properties, "camera.maxViewers"), mostOf(properties, "camera.maxPerAddress"),
                              key == null ? null : CameraTickets.of(Path.of(key), clock),
                              proxies == null ? List.of() : Arrays.stream(proxies.split(",")).map(String::strip).toList());
    }

    private static int mostOf(Map<String, String> properties, String property) {
        var value = properties.get(property);
        if (value == null) {
            return Integer.MAX_VALUE;
        }
        if (!value.matches("[1-9]\\d{0,8}")) {
            throw new IllegalArgumentException(property + ": \"" + value + "\" is not a number of browsers");
        }
        return Integer.parseInt(value);
    }

    private static int portOf(String property, String value) {
        try {
            int port = Integer.parseInt(value);
            if (port > 0 && port < 65536) {
                return port;
            }
        } catch (NumberFormatException e) {
            // Said below
        }
        throw new IllegalArgumentException(property + ": \"" + value + "\" is not a port");
    }

    public static void main(String[] args) throws InterruptedException {
        var feed = System.getProperty("camera.feed");
        if (feed == null) {
            System.err.println("Not starting: camera.feed must name the simulation's socket file");
            System.exit(2);
            return;
        }
        int port = args.length > 0 ? Integer.parseInt(args[0]) : Integer.getInteger("camera.port", DEFAULT_PORT);
        Others others;
        CameraDoor door;
        try {
            var system = System.getProperties();
            var properties = system.stringPropertyNames().stream().collect(Collectors.toMap(name -> name, system::getProperty));
            door = doorFrom(properties, Clock.system());
            others = othersFrom(properties);
        } catch (IllegalArgumentException | IOException e) {
            System.err.println("Not starting: " + (e instanceof IOException ? e : e.getMessage()));
            System.exit(2);
            return;
        }
        try (var server = start(port, Path.of(feed), Integer.getInteger("camera.worldPort", 0), others, door)) {
            Thread.currentThread().join();
        }
    }
}
