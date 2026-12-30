/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.websocket.WsContext;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * ESVO/ESVT rendering server.
 * <p>
 * Consumes entity streams from simulation servers, builds compact voxel
 * structures (CPU-based), and streams them to browser clients per-region.
 * <p>
 * Port 7090 by default. Use port 0 for dynamic assignment in tests.
 * <p>
 * Endpoints:
 * <ul>
 *   <li>GET  /api/health  - Health check with component status</li>
 *   <li>GET  /api/info    - Server capabilities and statistics</li>
 *   <li>GET  /api/metrics - Operational metrics</li>
 *   <li>POST /api/ws-ticket - Single-use WebSocket ticket (only when an API key is set)</li>
 *   <li>WS   /ws/render   - Region streaming WebSocket (Phase 3)</li>
 * </ul>
 * <p>
 * Thread-safe: uses AtomicBoolean for lifecycle state.
 *
 * @author hal.hildebrand
 */
public class RenderingServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RenderingServer.class);
    private static final String VERSION = "1.0.0-SNAPSHOT";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final RenderingServerConfig config;
    private final AdaptiveRegionManager regionManager;
    private final EntityStreamConsumer entityConsumer;
    private final AtomicBoolean started = new AtomicBoolean(false);
    // Single-use guard: set permanently after a failed start() so a retry on the same object
    // is rejected rather than silently submitting work to a shutdown executor pool (S1 fix,
    // Luciferase-7wzml.207). After a failed start() construct a new RenderingServer.
    private final AtomicBoolean failed = new AtomicBoolean(false);

    private Javalin app;
    private volatile long startTimeMs;
    private volatile Clock clock = Clock.system();

    // Phase 2 components
    private RegionBuilder regionBuilder;
    private RegionCache regionCache;

    // Phase 3 components
    private ViewportTracker viewportTracker;
    private RegionStreamer regionStreamer;

    // w1tk: Rate limiter (null if rate limiting disabled)
    private RateLimiter rateLimiter;
    private final ClientAddresses clientAddresses;
    private final java.util.Set<String> listedHosts;
    /** Refusals by the Host and Origin checks; the WARN for each is logged for the first and every 100th. */
    private final java.util.concurrent.atomic.AtomicLong hostRefusals = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong originRefusals = new java.util.concurrent.atomic.AtomicLong();

    // rp9u: Endpoint response cache (1s TTL to reduce overhead from frequent polling)
    private Cache<String, String> endpointCache;

    // bfgm: Scheduled executor for periodic dirty region backfill retry
    private ScheduledExecutorService backfillRetryExecutor;

    // vyik: Auth attempt rate limiters per client host (prevents brute force attacks)
    // Caffeine cache with 1-hour expiration prevents memory leak from unbounded client hosts
    private Cache<String, AuthAttemptRateLimiter> authLimiters;

    /**
     * Create rendering server with configuration.
     *
     * @param config Server configuration
     */
    public RenderingServer(RenderingServerConfig config) {
        this.config = config;
        this.clientAddresses = new ClientAddresses(config.trustedProxies());
        this.listedHosts = ClientAddresses.hostsOf(config.allowedOrigins());
        this.regionManager = new AdaptiveRegionManager(config);
        // Use the clock field (default Clock.system()) rather than a fresh Clock.system() literal so the
        // server and its EntityStreamConsumer share one clock instance from construction — closing the
        // construction-to-setClock() window where they could diverge (Luciferase-bshji).
        this.entityConsumer = new EntityStreamConsumer(
            config.upstreams(),
            regionManager,
            config.performance(),
            this.clock
        );

        log.info("RenderingServer created with config: port={}, regionLevel={}, upstreams={}",
                 config.port(), config.regionLevel(), config.upstreams().size());
    }

    /**
     * Set the clock for deterministic testing. Call it before {@link #start()}: the region cache stamps entries on
     * the clock's time base, and a switch while running would make them expire at the wrong moment. After
     * {@link #stop()} the cache is gone, so a clock set then is allowed and is the one a later start uses.
     *
     * @throws IllegalStateException if the server has been started
     */
    public void setClock(Clock clock) {
        if (started.get()) {
            throw new IllegalStateException("setClock must be called before start()");
        }
        this.clock = clock;
        this.regionManager.setClock(clock);
        this.entityConsumer.setClock(clock);
        if (regionBuilder != null) {
            regionBuilder.setClock(clock);
        }
        if (regionCache != null) {
            regionCache.setClock(clock);
        }
        if (viewportTracker != null) {
            viewportTracker.setClock(clock);
        }
        if (regionStreamer != null) {
            regionStreamer.setClock(clock);
        }
    }

    /**
     * Start the rendering server.
     *
     * <p>RenderingServer is single-use. If a previous call to {@code start()} failed and triggered
     * the partial-startup rollback, this method will throw {@link IllegalStateException} rather than
     * silently submitting work to a shutdown executor pool. Construct a new {@code RenderingServer}
     * after a failed start.
     *
     * @throws IllegalStateException if already started, or if a previous start() failed (single-use)
     */
    public void start() {
        if (failed.get()) {
            throw new IllegalStateException(
                "RenderingServer is single-use; construct a new instance after a failed start()");
        }

        // Fail fast on configuration errors, before the lifecycle flag flips or any resource (executor,
        // pool, cache) is created: a rejected configuration leaves the server stopped with nothing to
        // release (Luciferase-fd59k).
        validateStartConfig();

        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("RenderingServer already started");
        }
        // A concurrent start() that failed releases `started` only after setting `failed`; a thread that
        // passed the check above before that and won the CAS afterwards must not run on the rolled-back instance.
        if (failed.get()) {
            started.set(false);
            throw new IllegalStateException(
                "RenderingServer is single-use; construct a new instance after a failed start()");
        }

        log.info("Starting RenderingServer");

        // Everything below creates resources. Any failure rolls all of them back (single-use guard,
        // Luciferase-7wzml.207 S1; full rollback, Luciferase-fd59k).
        try {
            startResources();
        } catch (RuntimeException | Error e) {
            // Roll back BEFORE releasing `started`: a concurrent start() that wins the CAS mid-rollback would
            // have its fields nulled by rollbackStart(). `failed` goes up before `started` comes down.
            try {
                rollbackStart();
            } finally {
                failed.set(true);
                started.set(false);
            }
            throw e;
        }
        startTimeMs = clock.currentTimeMillis();

        log.info("RenderingServer started on {}:{}", config.effectiveBindHost(), port());
    }

    /**
     * Sub-protocol marker for ticket authentication, the only browser credential: the client offers
     * {@code [WS_TICKET_SUBPROTOCOL, ticket]} where the ticket came from {@code POST /api/ws-ticket}. A browser
     * cannot set an Authorization header on a WebSocket, and the long-lived key must not ride in a header a proxy
     * or a log records, so the key is never accepted there: a ticket is single-use and expires in
     * {@link WebSocketTickets#TTL_MS} ms. Javalin echoes the first offered protocol before auth runs, so the
     * marker MUST be offered first: only it is echoed, never the ticket. A handshake whose first protocol is not
     * the marker is refused with 400 (Luciferase-fd59k, Luciferase-x1was). The earlier
     * {@code luciferase.bearer} form, which carried the key itself, is refused the same way.
     */
    static final String WS_TICKET_SUBPROTOCOL = "luciferase.ticket";

    private volatile WebSocketTickets wsTickets;

    /** Tickets issued and not yet spent or swept (test seam: an unauthorized request must leave this at zero). */
    long outstandingTickets() {
        var tickets = wsTickets;
        return tickets == null ? 0 : tickets.outstanding();
    }

    /** The ticket a WebSocket upgrade offered in {@code [WS_TICKET_SUBPROTOCOL, ticket]} form, or null. */
    private static String webSocketTicket(WsContext ctx) {
        var offered = ctx.header("Sec-WebSocket-Protocol");
        if (offered == null) {
            return null;
        }
        var parts = offered.split(",");
        if (parts.length < 2 || !WS_TICKET_SUBPROTOCOL.equals(parts[0].trim())) {
            return null;
        }
        return parts[1].trim();
    }

    /**
     * The credential a WebSocket upgrade presented in its Authorization header (non-browser clients), in
     * {@code "Bearer <key>"} form, or null if it presented none.
     */
    private static String webSocketAuthorization(WsContext ctx) {
        return ctx.header("Authorization");
    }

    /**
     * Whether an Authorization header carries the API key. The one comparison of a presented key, for the REST
     * filter and the WebSocket upgrade alike: it takes the same time wherever the first wrong byte is
     * (Luciferase-8gdp). Neither caller may compare the header any other way.
     */
    private static boolean bearerMatches(String authorization, String apiKey) {
        var expected = "Bearer " + apiKey;
        return MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
                                     expected.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Check settings that make start() impossible, without creating anything.
     */
    private void validateStartConfig() {
        var security = config.security();
        if (security.tlsEnabled()) {
            var path = security.keystorePath();
            if (path == null || path.isBlank()) {
                throw new IllegalStateException(
                    "TLS is enabled but keystorePath is not set. Configure SecurityConfig.keystorePath "
                    + "(and keystorePassword/keyManagerPassword), or disable TLS.");
            }
            // wwi6: Validate keystore path exists before Jetty starts (for clear error messages)
            if (!Files.exists(Paths.get(path))) {
                throw new IllegalStateException(
                    "Keystore file not found: " + path +
                    ". Ensure the keystore file exists and the path is correct."
                );
            }
        }
    }

    private final AtomicBoolean tickerFellBack = new AtomicBoolean();
    /** The real time source the region cache falls back to when the injected clock cannot report elapsed time. */
    private final Clock systemTicker = Clock.system();

    /**
     * The cache's expiry time source: the server's clock, read on every call. {@link #setClock} is refused after
     * {@code start()}, so the clock the cache was stamped on is the clock it is read on, and a test that advances a
     * {@code TestClock} past {@code regionCacheTtlMs} sees the expiry. A clock that cannot report elapsed time
     * ({@code Clock.fixed}) leaves expiry on the system ticker, and that is logged once at debug.
     */
    private com.github.benmanes.caffeine.cache.Ticker clockTicker() {
        return () -> {
            try {
                return clock.nanoTime();
            } catch (UnsupportedOperationException e) {
                if (tickerFellBack.compareAndSet(false, true)) {
                    log.debug("Clock {} cannot report elapsed time; region cache expiry uses the system ticker",
                              clock.getClass().getSimpleName());
                }
                return systemTicker.nanoTime();
            }
        };
    }

    /**
     * Log a refusal caused by a header the client chose: the value is bounded to 80 characters with control
     * characters replaced, and the WARN is written for the first refusal and every 100th, so a page or a script
     * cannot fill the log.
     */
    private void logRefusal(java.util.concurrent.atomic.AtomicLong counter, String what, String value) {
        var n = counter.incrementAndGet();
        if (n == 1 || n % 100 == 0) {
            log.warn("{} (refusal {}): {}", what, n, ClientAddresses.forLog(value));
        }
    }

    /** Whether the Host header passes the loopback Host check; always true for a server bound beyond loopback. */
    private boolean hostAdmitted(String hostHeader) {
        return config.exposedBeyondLoopback() || ClientAddresses.permitsHost(hostHeader, listedHosts);
    }

    /**
     * The address a request counts against: the peer, or the forwarded client when the peer is a trusted proxy.
     * Every {@code X-Forwarded-For} line is read, joined in order, because a proxy may add its own line instead of
     * appending to the client's, and the client's line then comes first.
     */
    private String clientAddress(io.javalin.http.Context ctx) {
        var lines = java.util.Collections.list(ctx.req().getHeaders("X-Forwarded-For"));
        return clientAddresses.clientAddress(ctx.ip(), lines.isEmpty() ? null : String.join(",", lines));
    }

    private void startResources() {
        // Create Phase 2 components
        var ttl = java.time.Duration.ofMillis(config.performance().regionCacheTtlMs());
        regionBuilder = new RegionBuilder(config.build());
        regionBuilder.setClock(clock);

        regionCache = new RegionCache(
            config.cache().maxCacheMemoryBytes(),
            ttl,
            clockTicker(),
            config.cache().effectiveMaxPinnedBytes()
        );

        // Wire Phase 2 components to region manager
        regionManager.setBuilder(regionBuilder);
        regionManager.setCache(regionCache);

        // Create Phase 3 components
        viewportTracker = new ViewportTracker(
            regionManager,
            config.streaming()
        );
        viewportTracker.setClock(clock);

        regionStreamer = new RegionStreamer(
            viewportTracker,
            regionCache,
            regionManager,
            config.streaming()
        );
        regionStreamer.setClock(clock);

        // Wire RegionStreamer to AdaptiveRegionManager for build completion callbacks
        regionManager.setRegionStreamer(regionStreamer);

        // Backfill any existing dirty regions
        regionManager.backfillDirtyRegions();

        // bfgm: Schedule periodic backfill retry for dirty regions skipped due to queue backpressure
        backfillRetryExecutor = Executors.newScheduledThreadPool(1, r -> {
            var thread = new Thread(r, "backfill-retry");
            thread.setDaemon(true);
            return thread;
        });
        var backfillFailures = FailureLog.oncePerInterval("Periodic backfill retry", log,
                                                          () -> clock.currentTimeMillis());
        backfillRetryExecutor.scheduleAtFixedRate(
            new PeriodicTask("Periodic backfill retry", log, () -> clock.currentTimeMillis(), () -> {
                try {
                    int skipped = regionManager.backfillDirtyRegions();
                    if (skipped > 0) {
                        log.debug("Periodic backfill retry: {} regions still skipped due to queue backpressure", skipped);
                    }
                    backfillFailures.succeeded();
                } catch (Exception e) {
                    backfillFailures.failed(e);
                }
            }),
            10,   // Initial delay: 10 seconds
            10,   // Period: retry every 10 seconds
            TimeUnit.SECONDS
        );

        // w1tk: Initialize rate limiter if enabled
        if (config.security().rateLimitEnabled()) {
            rateLimiter = new RateLimiter(config.security().rateLimitRequestsPerMinute(), clock);
            log.info("Rate limiting enabled: {} requests/minute", config.security().rateLimitRequestsPerMinute());
        }

        // rp9u: Initialize endpoint response cache
        endpointCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(config.performance().endpointCacheExpireSec()))
            .maximumSize(config.performance().endpointCacheMaxSize())
            .build();

        // vyik: Initialize auth attempt rate limiter cache (1-hour expiration, 10k max)
        authLimiters = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

        app = Javalin.create(javalinConfig -> {
            javalinConfig.showJavalinBanner = false;
            javalinConfig.http.defaultContentType = "application/json";

            // jc5f: Configure TLS/HTTPS if enabled
            if (config.security().tlsEnabled()) {
                javalinConfig.jetty.modifyServer(server -> {
                    var sslContextFactory = new org.eclipse.jetty.util.ssl.SslContextFactory.Server();
                    sslContextFactory.setKeyStorePath(config.security().keystorePath());
                    sslContextFactory.setKeyStorePassword(config.security().keystorePassword());
                    sslContextFactory.setKeyManagerPassword(config.security().keyManagerPassword());

                    var httpsConfig = new org.eclipse.jetty.server.HttpConfiguration();
                    httpsConfig.setSecureScheme("https");
                    httpsConfig.setSecurePort(config.port());
                    httpsConfig.addCustomizer(new org.eclipse.jetty.server.SecureRequestCustomizer());

                    var httpsConnector = new org.eclipse.jetty.server.ServerConnector(
                        server,
                        new org.eclipse.jetty.server.SslConnectionFactory(sslContextFactory, "http/1.1"),
                        new org.eclipse.jetty.server.HttpConnectionFactory(httpsConfig)
                    );
                    // Javalin adds its own connector, the one carrying start(host, port), only when the
                    // server has none, so the replacement connector must carry the port and the bind host
                    // itself or it listens on a random port on every interface (Luciferase-8znoq.68).
                    httpsConnector.setPort(config.port());
                    httpsConnector.setHost(config.effectiveBindHost());

                    // Replace HTTP connector with HTTPS connector
                    server.setConnectors(new org.eclipse.jetty.server.Connector[]{httpsConnector});
                });

                log.info("TLS/HTTPS enabled with keystore: {}", config.security().keystorePath());
            }
        });

        // Host check for a server bound to loopback: a web page that points its own DNS name at 127.0.0.1 is
        // same-origin with the server, so Origin cannot protect the REST endpoints, but the page's name is
        // in Host. Every request must name localhost, a loopback literal or a listed origin's host, and
        // is refused with 403 before any limiter that counts failures and before any endpoint. A server bound
        // beyond loopback is not checked: its own name is not known here.
        if (!config.exposedBeyondLoopback()) {
            app.before(ctx -> {
                if (!hostAdmitted(ctx.header("Host"))) {
                    logRefusal(hostRefusals, "Request refused - Host not admitted", ctx.header("Host"));
                    ctx.status(403).json(Map.of("error", "Host not admitted"));
                    ctx.skipRemainingHandlers();
                }
            });
        }

        // w1tk: Add rate limiting filter. Registered ahead of the CORS and key handlers so that every request,
        // including a listed-origin preflight that those answer early, counts against the general limiter.
        if (rateLimiter != null) {
            app.before(ctx -> {
                String clientIp = clientAddress(ctx);
                if (!rateLimiter.allowRequest(clientIp)) {
                    throw new RateLimitExceededException();
                }
            });

            // Handle rate limit exceptions
            app.exception(RateLimitExceededException.class, (e, ctx) -> {
                ctx.status(429).json(Map.of("error", "Too Many Requests"));
            });
        }

        // jgpu: Add authentication filter (API key)
        if (config.security().apiKey() != null) {
            wsTickets = new WebSocketTickets(() -> clock.currentTimeMillis());
            // CORS for the ticket endpoint only, registered before the key check: a browser's preflight carries
            // no Authorization header, so it must be answered ahead of the filter that would refuse it.
            var allowedOrigins = java.util.Set.copyOf(config.allowedOrigins());
            app.before("/api/ws-ticket", ctx -> {
                var origin = ctx.header("Origin");
                if (origin == null || !allowedOrigins.contains(origin)) {
                    return;   // same-origin and non-browser requests send no Origin, or one that is not listed
                }
                ctx.header("Access-Control-Allow-Origin", origin);
                ctx.header("Vary", "Origin");
                if (ctx.method() == io.javalin.http.HandlerType.OPTIONS) {
                    ctx.header("Access-Control-Allow-Methods", "POST");
                    ctx.header("Access-Control-Allow-Headers", "Authorization");
                    ctx.header("Access-Control-Max-Age", "600");
                    ctx.status(204);
                    ctx.skipRemainingHandlers();
                }
            });
            app.before("/api/*", ctx -> {
                var clientHost = clientAddress(ctx);

                // vyik: Check if client is blocked due to too many failed REST auth attempts
                var authLimiter = authLimiters.get(clientHost,
                    id -> new AuthAttemptRateLimiter(clock));

                if (authLimiter.isBlocked()) {
                    log.warn("REST auth failed - rate limit exceeded: ip={}", clientHost);
                    ctx.status(429).json(Map.of("error", "Too many failed authentication attempts"));
                    ctx.skipRemainingHandlers();
                    return;
                }

                String authHeader = ctx.header("Authorization");

                // Check for Bearer token format
                if (authHeader == null || !authHeader.startsWith("Bearer ")) {
                    authLimiter.recordFailedAttempt();
                    log.warn("REST auth failed - missing/malformed header: ip={}", clientHost);
                    ctx.status(401).json(Map.of("error", "Unauthorized"));
                    ctx.skipRemainingHandlers();
                    return;
                }

                if (!bearerMatches(authHeader, config.security().apiKey())) {
                    if (!authLimiter.recordFailedAttempt()) {
                        log.warn("REST auth failed - rate limit exceeded after failed attempt: ip={}", clientHost);
                        ctx.status(429).json(Map.of("error", "Too many failed authentication attempts"));
                    } else {
                        log.warn("REST auth failed - invalid credentials: ip={}", clientHost);
                        ctx.status(401).json(Map.of("error", "Unauthorized"));
                    }
                    ctx.skipRemainingHandlers();   // the endpoint must not run, or answer, for a refused request
                    return;
                }

                // vyik: Record successful auth (resets rate limiter)
                authLimiter.recordSuccess();
                // Authentication successful - continue to endpoint
            });
        }

        // REST endpoints
        app.get("/api/health", this::handleHealth);
        app.get("/api/info", this::handleInfo);
        app.get("/api/metrics", this::handleMetrics);  // M2: New metrics endpoint
        if (config.security().apiKey() != null) {
            // The /api/* filter above has already checked the key. The ticket stands in for it on the upgrade.
            app.post("/api/ws-ticket", ctx -> {
                ctx.header("Cache-Control", "no-store");
                ctx.json(Map.of("ticket", wsTickets.issue(), "expiresInMs", WebSocketTickets.TTL_MS));
            });
        }

        // Upgrade checks, made before Javalin accepts the handshake. Two things are enforced:
        //  - Origin (always): a browser sends it and a page cannot forge it, so a page this server does not
        //    admit is refused with 403. A client with no Origin header is not a browser and passes.
        //    See ClientAddresses.permitsUpgrade for the rules for a keyless and for a keyed server.
        //  - The sub-protocol (only when an API key is set): Javalin echoes the first offered
        //    Sec-WebSocket-Protocol before auth runs, so a client that offers the key first would get it echoed
        //    back. That handshake is refused with 400 and the echo dropped. A keyless server has no key to leak.
        var upgradeOrigins = java.util.Set.copyOf(config.allowedOrigins());
        var keyless = config.security().apiKey() == null;
        app.wsBeforeUpgrade("/ws/render", ctx -> {
            if (!hostAdmitted(ctx.header("Host"))) {
                logRefusal(hostRefusals, "WebSocket upgrade refused - Host not admitted", ctx.header("Host"));
                ctx.res().setHeader("Sec-WebSocket-Protocol", null);
                throw new io.javalin.http.ForbiddenResponse("Host not admitted");
            }
            var origin = ctx.header("Origin");
            if (!ClientAddresses.permitsUpgrade(origin, ctx.header("Host"), upgradeOrigins, keyless)) {
                logRefusal(originRefusals, "WebSocket upgrade refused - origin not admitted", origin);
                ctx.res().setHeader("Sec-WebSocket-Protocol", null);
                throw new io.javalin.http.ForbiddenResponse("Origin not admitted");
            }
            if (!keyless) {
                var offered = ctx.header("Sec-WebSocket-Protocol");
                if (offered != null && !WS_TICKET_SUBPROTOCOL.equals(offered.split(",")[0].trim())) {
                    ctx.res().setHeader("Sec-WebSocket-Protocol", null);
                    throw new io.javalin.http.BadRequestResponse(
                        "The first offered Sec-WebSocket-Protocol must be " + WS_TICKET_SUBPROTOCOL);
                }
            }
        });

        // WebSocket endpoint - Phase 3 streaming
        app.ws("/ws/render", ws -> {
            ws.onConnect(ctx -> {
                // biom: WebSocket authentication (8gdp: constant-time comparison, vyik: brute force protection)
                var apiKey = config.security().apiKey();
                if (apiKey != null) {
                    var sessionId = ctx.sessionId();
                    // vyik: Track auth attempts by remote socket IP (host-header-independent)
                    var remoteAddr = ctx.session.getRemoteAddress();
                    var peerHost = (remoteAddr instanceof InetSocketAddress isa)
                        ? isa.getAddress().getHostAddress()
                        : remoteAddr.toString();
                    var forwardedLines = ctx.session.getUpgradeRequest().getHeaders("X-Forwarded-For");
                    var clientHost = clientAddresses.clientAddress(
                        peerHost, forwardedLines == null || forwardedLines.isEmpty() ? null : String.join(",", forwardedLines));

                    // vyik: Check if client is blocked due to too many failed auth attempts
                    var authLimiter = authLimiters.get(clientHost,
                        id -> new AuthAttemptRateLimiter(clock));

                    if (authLimiter.isBlocked()) {
                        log.warn("WebSocket auth failed - rate limit exceeded: sessionId={}", sessionId);
                        ctx.closeSession(4003, "Too many failed authentication attempts");
                        return;  // Do not delegate to regionStreamer
                    }

                    var ticket = webSocketTicket(ctx);
                    var authHeader = ticket != null ? null : webSocketAuthorization(ctx);
                    if (ticket == null && authHeader == null) {
                        authLimiter.recordFailedAttempt();
                        log.warn("WebSocket auth failed - missing credential: sessionId={}", sessionId);
                        ctx.closeSession(4003, "Unauthorized");
                        return;  // Do not delegate to regionStreamer
                    }

                    boolean authorized;
                    if (ticket != null) {
                        // Single-use: redeem() spends the ticket whether or not it is still in date.
                        authorized = wsTickets.redeem(ticket);
                    } else {
                        authorized = bearerMatches(authHeader, apiKey);
                    }

                    if (!authorized) {
                        if (!authLimiter.recordFailedAttempt()) {
                            log.warn("WebSocket auth failed - rate limit exceeded after failed attempt: sessionId={}", sessionId);
                            ctx.closeSession(4003, "Too many failed authentication attempts");
                        } else {
                            log.warn("WebSocket auth failed - invalid credentials: sessionId={}", sessionId);
                            ctx.closeSession(4003, "Unauthorized");
                        }
                        return;  // Do not delegate to regionStreamer
                    }

                    // vyik: Record successful auth (resets rate limiter)
                    authLimiter.recordSuccess();
                }
                regionStreamer.onConnect(ctx);
            });
            ws.onMessage(msgCtx -> regionStreamer.onMessage(msgCtx, msgCtx.message()));
            ws.onClose(closeCtx -> regionStreamer.onClose(closeCtx, closeCtx.status(), closeCtx.reason()));
            ws.onError(regionStreamer::onError);
        });

        // Start consuming upstream entity streams and Phase 3 streaming BEFORE opening
        // the HTTP/WS listener. An incoming WS onConnect arriving between app.start() and
        // regionStreamer.start() would reach an unstarted streamer. Both start() calls are
        // outbound-only (gRPC reconnect loop + daemon thread) — neither requires the
        // listener to be open first, so this reorder is safe.
        entityConsumer.start();

        // Start Phase 3 streaming
        regionStreamer.start();

        warnIfExposed();
        app.start(config.effectiveBindHost(), config.port());
    }

    /**
     * Log, at start, what a listener reachable beyond this machine lacks: an API key (anyone who can connect reads
     * entity positions, metrics and the stream) or TLS (an API key and every frame cross the network in clear text).
     * The two cases have their own messages. Starting is not refused, so a deliberate bind keeps working;
     * {@link RenderingServerConfig#validate()} is the check that refuses.
     */
    private void warnIfExposed() {
        if (!config.exposedBeyondLoopback()) {
            return;
        }
        var host = config.effectiveBindHost();
        if (config.security().apiKey() == null) {
            log.warn("RenderingServer listens on {} with no API key: anyone who can reach the port can read the entity "
                     + "stream and /api/metrics. Configure an API key, or bind {} (loopback).",
                     host, RenderingServerConfig.DEFAULT_BIND_HOST);
        }
        if (!config.security().tlsEnabled()) {
            log.warn("RenderingServer listens on {} without TLS: {}traffic crosses the network in clear text. "
                     + "Enable TLS or terminate it in front of this port.",
                     host, config.security().apiKey() != null ? "the API key and all " : "all ");
        }
    }

    /**
     * Release everything startResources() may have created. Safe at any point of a partial start:
     * each step tolerates a component that was never created or never started.
     */
    private void rollbackStart() {
        if (backfillRetryExecutor != null) {
            backfillRetryExecutor.shutdownNow();
            backfillRetryExecutor = null;
        }
        try { entityConsumer.close(); } catch (Exception ignored) {}
        if (regionStreamer != null) {
            try { regionStreamer.stop();  } catch (Exception ignored) {}
            try { regionStreamer.close(); } catch (Exception ignored) {}
            regionStreamer = null;
        }
        if (regionBuilder != null) {
            try { regionBuilder.close(); } catch (Exception ignored) {}
            regionBuilder = null;
        }
        if (regionCache != null) {
            try { regionCache.close(); } catch (Exception ignored) {}
            regionCache = null;
        }
        if (app != null) {
            try { app.stop(); } catch (Exception ignored) {}
            app = null;
        }
        viewportTracker = null;
    }

    /**
     * Stop the rendering server gracefully.
     */
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            log.warn("RenderingServer not started, ignoring stop()");
            return;
        }

        log.info("Stopping RenderingServer");

        // bfgm: Stop periodic backfill retry executor
        if (backfillRetryExecutor != null) {
            backfillRetryExecutor.shutdown();
            try {
                if (!backfillRetryExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    backfillRetryExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                backfillRetryExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            backfillRetryExecutor = null;
        }

        // Stop consuming entity streams
        entityConsumer.close();

        // Stop Phase 3 streaming
        if (regionStreamer != null) {
            regionStreamer.stop();
            regionStreamer.close();
            regionStreamer = null;
        }

        // rp9u: Clear endpoint cache
        if (endpointCache != null) {
            endpointCache.invalidateAll();
        }

        // Close Phase 2 components
        if (regionBuilder != null) {
            regionBuilder.close();
            regionBuilder = null;
        }
        if (regionCache != null) {
            regionCache.close();
            regionCache = null;
        }

        // Stop Javalin server
        if (app != null) {
            app.stop();
            app = null;
        }

        // Luciferase-zwyf2: release the viewport tracker reference too (consistent with the other
        // components nulled above) so a stopped server does not retain stale tracker state.
        viewportTracker = null;

        log.info("RenderingServer stopped");
    }

    /**
     * Check if server is started.
     */
    public boolean isStarted() {
        return started.get();
    }

    /**
     * Get the actual port the server is listening on.
     *
     * @return port number, or -1 if not started
     */
    public int port() {
        return app != null ? app.port() : -1;
    }

    /**
     * The socket address the listener is actually bound to, read from the open server socket rather than
     * from the configuration, or null when the server is not started. A wildcard bind reports an address
     * for which {@link java.net.InetAddress#isAnyLocalAddress()} is true.
     */
    InetSocketAddress boundAddress() {
        var current = app;
        if (current == null) {
            return null;
        }
        for (var connector : current.jettyServer().server().getConnectors()) {
            if (connector instanceof ServerConnector sc && sc.getTransport() instanceof java.nio.channels.ServerSocketChannel ch) {
                try {
                    return (InetSocketAddress) ch.getLocalAddress();
                } catch (java.io.IOException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Get the region manager.
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> This getter is public to support integration testing and monitoring.
     * The RegionManager is a core component that maintains region state and coordinates
     * entity updates. Tests need access to verify region lifecycle (creation, updates,
     * cleanup) and entity tracking across different scenarios.
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Integration tests use this to verify region state transitions,
     *       entity distribution, and cleanup behavior (see BuildIntegrationTest,
     *       RenderingServerTest, RenderingServerStreamingTest)</li>
     *   <li><b>Monitoring:</b> External monitoring tools can query region statistics
     *       without direct access to internal state</li>
     *   <li><b>NOT for production code:</b> Production code within the same module should
     *       use direct field access or proper dependency injection instead</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li>RegionManager reference is immutable - created in constructor, never changes</li>
     *   <li>Thread-safe - RegionManager uses internal synchronization for state access</li>
     *   <li>Always non-null - initialized eagerly in constructor</li>
     * </ul>
     *
     * @return The AdaptiveRegionManager instance (never null)
     */
    public AdaptiveRegionManager getRegionManager() {
        return regionManager;
    }

    /**
     * Get the entity stream consumer.
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> Public visibility enables testing of upstream entity consumption
     * and connection management. The EntityStreamConsumer handles gRPC connections to
     * simulation servers and feeds entity updates to the region manager.
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Tests verify upstream connection lifecycle, entity stream
     *       processing, and error handling</li>
     *   <li><b>Monitoring:</b> External monitoring can check upstream connection health
     *       and consumption statistics</li>
     *   <li><b>NOT for production integration:</b> Production code should not directly
     *       manipulate the entity consumer - use RenderingServerConfig.upstreams() instead</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li>EntityConsumer reference is immutable - created in constructor</li>
     *   <li>Thread-safe - EntityConsumer uses internal synchronization</li>
     *   <li>Always non-null - initialized eagerly in constructor</li>
     *   <li>Lifecycle coupled to RenderingServer - start() and stop() control consumption</li>
     * </ul>
     *
     * @return The EntityStreamConsumer instance (never null)
     */
    public EntityStreamConsumer getEntityConsumer() {
        return entityConsumer;
    }

    /**
     * Get the region builder (Phase 2).
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> Public visibility supports testing of CPU-based ESVO build
     * operations, build queue management, and performance metrics collection. The RegionBuilder
     * is a lazy-initialized component (null before start()) that manages the
     * operations for region construction.
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Integration tests verify build queue behavior, build completion
     *       callbacks, and performance metrics (see BuildIntegrationTest)</li>
     *   <li><b>Monitoring:</b> External tools can query build statistics (total builds,
     *       failures, average build time, queue depth) via this getter</li>
     *   <li><b>NOT for direct build triggering:</b> Tests should not call RegionBuilder methods
     *       directly - use RegionManager.markDirty() to trigger builds through proper channels</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li><b>Lifecycle-dependent:</b> Returns null before start() called - always check for null</li>
     *   <li><b>Cleared on stop():</b> Set to null when server stops - reference becomes invalid</li>
     *   <li>Thread-safe - RegionBuilder uses internal synchronization for build operations</li>
     *   <li>Builds run on CPU - no OpenCL context required</li>
     * </ul>
     *
     * @return RegionBuilder instance, or null if server not started or already stopped
     */
    public RegionBuilder getRegionBuilder() {
        return regionBuilder;
    }

    /**
     * Get the region cache (Phase 2).
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> Public visibility enables testing of cache behavior (pinning,
     * eviction, memory pressure) and monitoring of cache statistics. The RegionCache
     * implements a two-tier caching strategy with pinned regions (in-memory) and
     * unpinned regions (Caffeine-managed with TTL/LRU eviction).
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Integration tests verify cache lifecycle, pinning behavior,
     *       eviction under memory pressure, and cache statistics accuracy (see BuildIntegrationTest)</li>
     *   <li><b>Monitoring:</b> External monitoring tools can query cache health: hit rate,
     *       eviction count, memory usage, pinned/unpinned counts</li>
     *   <li><b>NOT for direct cache manipulation:</b> Tests should not call put()/get()
     *       directly - use RegionManager operations that trigger caching through proper workflow</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li><b>Lifecycle-dependent:</b> Returns null before start() called - always check for null</li>
     *   <li><b>Cleared on stop():</b> Set to null when server stops - reference becomes invalid</li>
     *   <li>Thread-safe - RegionCache uses ConcurrentHashMap and Caffeine for concurrency</li>
     *   <li>Memory-bounded - Automatically evicts unpinned regions when approaching maxCacheMemoryBytes</li>
     * </ul>
     *
     * @return RegionCache instance, or null if server not started or already stopped
     */
    public RegionCache getRegionCache() {
        return regionCache;
    }

    /**
     * Get the viewport tracker (Phase 3).
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> Public visibility supports testing of client viewport tracking,
     * frustum culling, and visible region calculation. The ViewportTracker maintains
     * per-client viewport state and determines which regions should be streamed based
     * on client camera position and frustum.
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Tests verify viewport registration, viewport updates from
     *       WebSocket messages, frustum culling accuracy, and client lifecycle management</li>
     *   <li><b>Monitoring:</b> External monitoring can query active client count and
     *       per-client viewport state</li>
     *   <li><b>NOT for direct viewport manipulation:</b> Viewport updates should only
     *       come through WebSocket protocol messages, not direct method calls</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li><b>Lifecycle-dependent:</b> Returns null before start() called - always check for null</li>
     *   <li><b>Cleared on stop():</b> Set to null when server stops - reference becomes invalid</li>
     *   <li>Thread-safe - ViewportTracker uses ConcurrentHashMap for client state</li>
     *   <li>Client state is ephemeral - cleared when WebSocket connection closes</li>
     * </ul>
     *
     * @return ViewportTracker instance, or null if server not started or already stopped
     */
    public ViewportTracker getViewportTracker() {
        return viewportTracker;
    }

    /**
     * Get the region streamer (Phase 3).
     * <p>
     * <b>Visibility: Public</b>
     * <p>
     * <b>Rationale:</b> Public visibility enables testing of WebSocket streaming behavior,
     * client session management, and region delivery verification. The RegionStreamer
     * coordinates region streaming to browser clients based on viewport visibility and
     * region cache availability.
     * <p>
     * <b>Usage Guidelines:</b>
     * <ul>
     *   <li><b>Testing:</b> Integration tests verify WebSocket protocol compliance, region
     *       streaming triggers (viewport updates, build completions), message serialization,
     *       and client session lifecycle (see RenderingServerStreamingTest)</li>
     *   <li><b>Monitoring:</b> External monitoring can query active WebSocket connections,
     *       streaming statistics, and per-client delivery metrics</li>
     *   <li><b>NOT for direct streaming control:</b> Region streaming should be triggered
     *       by proper events (viewport updates, build completions), not direct method calls</li>
     * </ul>
     * <p>
     * <b>Constraints:</b>
     * <ul>
     *   <li><b>Lifecycle-dependent:</b> Returns null before start() called - always check for null</li>
     *   <li><b>Cleared on stop():</b> Set to null when server stops - reference becomes invalid</li>
     *   <li>Thread-safe - RegionStreamer uses internal synchronization and executor for streaming</li>
     *   <li>WebSocket lifecycle coupled to Javalin server - stop() disconnects all clients</li>
     *   <li>Requires RegionCache and ViewportTracker - streaming fails if dependencies unavailable</li>
     * </ul>
     *
     * @return RegionStreamer instance, or null if server not started or already stopped
     */
    public RegionStreamer getRegionStreamer() {
        return regionStreamer;
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Handle /api/health endpoint.
     * <p>
     * Returns: {"status":"healthy","uptime":12345,"regions":42,"entities":156}
     * <p>
     * rp9u: Cached for 1 second to reduce overhead from frequent monitoring polls.
     */
    private void handleHealth(Context ctx) {
        // rp9u: Check cache first
        String cached = endpointCache.getIfPresent("health");
        if (cached != null) {
            ctx.contentType("application/json").result(cached);
            return;
        }

        // Compute fresh response
        long uptime = clock.currentTimeMillis() - startTimeMs;
        var regions = regionManager.getAllRegions();
        int totalEntities = regions.stream()
            .mapToInt(r -> {
                var state = regionManager.getRegionState(r);
                return state != null ? state.entities().size() : 0;
            })
            .sum();

        var response = Map.of(
            "status", "healthy",
            "uptime", uptime,
            "regions", regions.size(),
            "entities", totalEntities
        );

        // Serialize to JSON and cache
        try {
            String jsonString = JSON_MAPPER.writeValueAsString(response);
            endpointCache.put("health", jsonString);
            ctx.contentType("application/json").result(jsonString);
        } catch (Exception e) {
            log.error("Failed to serialize health response", e);
            ctx.json(response);  // Fallback to Javalin's JSON serialization
        }
    }

    /**
     * Handle /api/info endpoint.
     * <p>
     * Returns server capabilities and configuration.
     */
    private void handleInfo(Context ctx) {
        // Use HashMap for >10 entries (Map.of() has max 10 pairs)
        var info = new java.util.HashMap<String, Object>();
        info.put("version", VERSION);
        info.put("port", port());

        // 1sa4: Redact upstream URIs if security enabled
        if (config.security().redactSensitiveInfo()) {
            // Show count only, hide URIs
            info.put("upstreamCount", config.upstreams().size());
        } else {
            // Show full upstream details
            var upstreamsInfo = config.upstreams().stream()
                .map(u -> Map.of(
                    "uri", u.uri().toString(),
                    "label", u.label()
                ))
                .collect(Collectors.toList());
            info.put("upstreams", upstreamsInfo);
        }

        info.put("regionLevel", config.regionLevel());
        info.put("gridResolution", config.build().gridResolution());
        info.put("maxBuildDepth", config.build().maxBuildDepth());
        info.put("buildPoolSize", config.build().buildPoolSize());
        info.put("structureType", "ESVO");  // Default structure type
        info.put("worldMin", regionManager.worldMin());
        info.put("worldMax", regionManager.worldMax());
        info.put("regionSize", regionManager.regionSize());
        info.put("regionsPerAxis", regionManager.regionsPerAxis());

        ctx.json(info);
    }

    /**
     * Handle /api/metrics endpoint (M2).
     * <p>
     * Returns builder and cache statistics.
     * <p>
     * rp9u: Cached for 1 second to reduce overhead from frequent monitoring polls.
     */
    private void handleMetrics(Context ctx) {
        // rp9u: Check cache first
        String cached = endpointCache.getIfPresent("metrics");
        if (cached != null) {
            ctx.contentType("application/json").result(cached);
            return;
        }

        // Compute fresh response
        var metrics = new java.util.HashMap<String, Object>();

        // Builder metrics
        if (regionBuilder != null) {
            var builderMetrics = new java.util.HashMap<String, Object>();
            builderMetrics.put("totalBuilds", regionBuilder.getTotalBuilds());
            builderMetrics.put("failedBuilds", regionBuilder.getFailedBuilds());
            builderMetrics.put("queueDepth", regionBuilder.getQueueDepth());
            builderMetrics.put("avgBuildTimeMs",
                (double) regionBuilder.getAverageBuildTimeNs() / 1_000_000.0);
            metrics.put("builder", builderMetrics);
        }

        // Backfill and build-retry metrics (Luciferase-n4pik)
        var backfillMetrics = new java.util.HashMap<String, Object>();
        backfillMetrics.put("runs", regionManager.backfillRuns());
        backfillMetrics.put("buildsScheduled", regionManager.backfillBuildsScheduled());
        backfillMetrics.put("lastRunBuildsScheduled", regionManager.lastBackfillScheduled());
        backfillMetrics.put("regionsSkipped", regionManager.backfillRegionsSkipped());
        metrics.put("backfill", backfillMetrics);
        var streamer = regionStreamer;
        if (streamer != null) {
            var streamingMetrics = new java.util.HashMap<String, Object>();
            streamingMetrics.put("buildRetriesExhausted", streamer.buildRetriesExhaustedCount());
            streamingMetrics.put("backpressureSkips", streamer.backpressureSkipCount());
            metrics.put("streaming", streamingMetrics);
        }

        // Cache metrics
        if (regionCache != null) {
            var cacheStats = regionCache.getStats();
            var cacheMetrics = new java.util.HashMap<String, Object>();
            cacheMetrics.put("pinnedCount", cacheStats.pinnedCount());
            cacheMetrics.put("unpinnedCount", cacheStats.unpinnedCount());
            cacheMetrics.put("totalCount", cacheStats.totalCount());
            cacheMetrics.put("totalMemoryBytes", cacheStats.totalMemoryBytes());
            cacheMetrics.put("caffeineHitRate", cacheStats.caffeineHitRate());
            cacheMetrics.put("caffeineMissRate", cacheStats.caffeineMissRate());
            cacheMetrics.put("caffeineEvictionCount", cacheStats.caffeineEvictionCount());
            cacheMetrics.put("memoryPressure", cacheStats.memoryPressure());
            cacheMetrics.put("pinsRefused", regionCache.getPinsRefused());
            metrics.put("cache", cacheMetrics);
        }

        // Rate limiter metrics (znlz)
        if (rateLimiter != null) {
            var rateLimitMetrics = new java.util.HashMap<String, Object>();
            rateLimitMetrics.put("rejectionCount", rateLimiter.getRejectionCount());
            metrics.put("rateLimiter", rateLimitMetrics);
        }

        // Serialize to JSON and cache
        try {
            String jsonString = JSON_MAPPER.writeValueAsString(metrics);
            endpointCache.put("metrics", jsonString);
            ctx.contentType("application/json").result(jsonString);
        } catch (Exception e) {
            log.error("Failed to serialize metrics response", e);
            ctx.json(metrics);  // Fallback to Javalin's JSON serialization
        }
    }
}
