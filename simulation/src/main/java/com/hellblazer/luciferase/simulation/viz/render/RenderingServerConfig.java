/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.util.List;

/**
 * Configuration for the rendering server.
 * <p>
 * Uses composition pattern with SecurityConfig, CacheConfig, BuildConfig, StreamingConfig, and PerformanceConfig sub-records.
 * <p>
 * Thread-safe: immutable record.
 *
 * @param port                 Server listen port (0 for dynamic assignment in tests)
 * @param upstreams            List of upstream simulation server configurations
 * @param regionLevel          Octree depth for region subdivision (3-6, default 4 = 16^3 regions)
 * @param security             Security configuration (API keys, TLS, rate limiting)
 * @param cache                Cache configuration (memory limits)
 * @param build                Build configuration (pool size, queue depth, circuit breaker)
 * @param maxEntitiesPerRegion Limit entities per region to prevent unbounded accumulation
 * @param streaming            Streaming configuration (viewport tracking, LOD thresholds)
 * @param performance          Performance tuning configuration (timeouts, buffer sizes, cache parameters)
 * @param worldMin             Minimum world coordinate on each axis (default 0.0)
 * @param worldMax             Maximum world coordinate on each axis (default 1024.0)
 * @param bindHost             Address the HTTP and WebSocket listener binds to; null or blank means loopback
 *                             ({@value #DEFAULT_BIND_HOST}), so the server is reachable from this machine only.
 *                             Set it to a host or interface address to expose the server, or to
 *                             {@value #WILDCARD_BIND_HOST} to listen on every interface. Behind a non-loopback
 *                             bind, enable TLS and an API key: {@link #validate()} refuses a configuration without them, and
 *                             {@code RenderingServer.start()} logs a warning for each one missing.
 * @param allowedOrigins       Browser origins (scheme, host, port: {@code http://localhost:8080}) whose pages may call
 *                             {@code POST /api/ws-ticket} from another origin. Empty by default: the rendering
 *                             server serves no pages, so only a page on the same origin behind a reverse proxy,
 *                             or a non-browser client, can get a ticket. Exact origins only; {@code *} is
 *                             refused. Only that one endpoint answers CORS. The list also gates the WebSocket upgrade:
 *                             see {@code SECURITY.md}.
 * @param trustedProxies       IP address literals of reverse proxies whose {@code X-Forwarded-For} header is believed
 *                             (no names, no ranges). Empty by default: the header is ignored and every request counts
 *                             against its peer address. List only addresses that no other program can connect from;
 *                             a listed address is believed about every client it names, so the proxy must append to
 *                             the header or add its own line. A peer that is not listed is never believed.
 * @author hal.hildebrand
 */
public record RenderingServerConfig(
    int port,
    List<UpstreamConfig> upstreams,
    int regionLevel,
    SecurityConfig security,
    CacheConfig cache,
    BuildConfig build,
    int maxEntitiesPerRegion,
    StreamingConfig streaming,
    PerformanceConfig performance,
    float worldMin,
    float worldMax,
    String bindHost,
    List<String> allowedOrigins,
    List<String> trustedProxies
) {
    /** Bind address used when {@code bindHost} is not set: loopback, as for the VON socket transport. */
    public static final String DEFAULT_BIND_HOST = "127.0.0.1";

    /** Bind address that listens on every interface. Never the default; it must be configured. */
    public static final String WILDCARD_BIND_HOST = "0.0.0.0";

    /**
     * Same as the canonical constructor with no bind host, so the server binds loopback.
     */
    public RenderingServerConfig(int port, List<UpstreamConfig> upstreams, int regionLevel, SecurityConfig security,
                                 CacheConfig cache, BuildConfig build, int maxEntitiesPerRegion,
                                 StreamingConfig streaming, PerformanceConfig performance,
                                 float worldMin, float worldMax) {
        this(port, upstreams, regionLevel, security, cache, build, maxEntitiesPerRegion, streaming,
             performance, worldMin, worldMax, null, List.of(), List.of());
    }

    /**
     * Same as the canonical constructor with no allowed origins, so no other origin may call the ticket endpoint.
     */
    public RenderingServerConfig(int port, List<UpstreamConfig> upstreams, int regionLevel, SecurityConfig security,
                                 CacheConfig cache, BuildConfig build, int maxEntitiesPerRegion,
                                 StreamingConfig streaming, PerformanceConfig performance,
                                 float worldMin, float worldMax, String bindHost) {
        this(port, upstreams, regionLevel, security, cache, build, maxEntitiesPerRegion, streaming,
             performance, worldMin, worldMax, bindHost, List.of(), List.of());
    }

    /**
     * Same as the canonical constructor with no trusted proxies, so {@code X-Forwarded-For} is ignored.
     */
    public RenderingServerConfig(int port, List<UpstreamConfig> upstreams, int regionLevel, SecurityConfig security,
                                 CacheConfig cache, BuildConfig build, int maxEntitiesPerRegion,
                                 StreamingConfig streaming, PerformanceConfig performance,
                                 float worldMin, float worldMax, String bindHost, List<String> allowedOrigins) {
        this(port, upstreams, regionLevel, security, cache, build, maxEntitiesPerRegion, streaming,
             performance, worldMin, worldMax, bindHost, allowedOrigins, List.of());
    }

    public RenderingServerConfig {
        if (bindHost != null && bindHost.isBlank()) {
            bindHost = null;
        }
        allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
        for (var proxy : trustedProxies) {
            if (ClientAddresses.normalize(proxy) == null) {
                throw new IllegalArgumentException(
                    "trustedProxies takes IP address literals such as 10.0.0.5 (no names, no ranges): " + proxy);
            }
        }
        for (var origin : allowedOrigins) {
            if (origin == null || origin.isBlank() || origin.equals("*")
                || !(origin.startsWith("http://") || origin.startsWith("https://"))
                || origin.indexOf('/', origin.indexOf("//") + 2) >= 0
                || origin.length() <= origin.indexOf("//") + 2) {
                throw new IllegalArgumentException(
                    "allowedOrigins takes exact origins such as http://localhost:8080 (no *, no path): " + origin);
            }
        }
    }

    /**
     * The address the listener binds to: the configured {@code bindHost}, or loopback when none is set.
     */
    public String effectiveBindHost() {
        return bindHost != null ? bindHost : DEFAULT_BIND_HOST;
    }

    /**
     * Whether the listener accepts connections from other machines: true unless the effective bind host
     * is a loopback address.
     */
    public boolean exposedBeyondLoopback() {
        try {
            return !java.net.InetAddress.getByName(effectiveBindHost()).isLoopbackAddress();
        } catch (java.net.UnknownHostException e) {
            return true;   // an unresolvable name is not known to be loopback
        }
    }

    /**
     * Copy of this configuration that binds to {@code host}; null or blank restores the loopback default.
     */
    public RenderingServerConfig withBindHost(String host) {
        return new RenderingServerConfig(port, upstreams, regionLevel, security, cache, build,
                                         maxEntitiesPerRegion, streaming, performance, worldMin, worldMax, host,
                                         allowedOrigins, trustedProxies);
    }

    /**
     * Copy of this configuration with the given security settings.
     */
    public RenderingServerConfig withSecurity(SecurityConfig newSecurity) {
        return new RenderingServerConfig(port, upstreams, regionLevel, newSecurity, cache, build,
                                         maxEntitiesPerRegion, streaming, performance, worldMin, worldMax, bindHost,
                                         allowedOrigins, trustedProxies);
    }

    /**
     * Copy of this configuration that lets pages from {@code origins} call the ticket endpoint cross-origin.
     */
    public RenderingServerConfig withAllowedOrigins(List<String> origins) {
        return new RenderingServerConfig(port, upstreams, regionLevel, security, cache, build,
                                         maxEntitiesPerRegion, streaming, performance, worldMin, worldMax, bindHost,
                                         origins, trustedProxies);
    }

    /**
     * Copy of this configuration that believes {@code X-Forwarded-For} from the given proxy addresses.
     */
    public RenderingServerConfig withTrustedProxies(List<String> proxies) {
        return new RenderingServerConfig(port, upstreams, regionLevel, security, cache, build,
                                         maxEntitiesPerRegion, streaming, performance, worldMin, worldMax, bindHost,
                                         allowedOrigins, proxies);
    }

    /**
     * Validate configuration for cross-field consistency.
     * <p>
     * Throws IllegalArgumentException if API key authentication is enabled without TLS, or if the server binds
     * beyond loopback without an API key or without TLS. {@code RenderingServer.start()} does not call it; it
     * logs a warning for the exposed cases instead, so call this where a configuration is built.
     *
     * @throws IllegalArgumentException if configuration is invalid
     */
    public void validate() {
        if (security.apiKey() != null && !security.tlsEnabled()) {
            throw new IllegalArgumentException(
                "TLS must be enabled when using API key authentication"
            );
        }
        if (exposedBeyondLoopback()) {
            if (security.apiKey() == null) {
                throw new IllegalArgumentException(
                    "bindHost " + effectiveBindHost() + " is reachable beyond this machine: an API key is required"
                );
            }
            if (!security.tlsEnabled()) {
                throw new IllegalArgumentException(
                    "bindHost " + effectiveBindHost() + " is reachable beyond this machine: TLS must be enabled"
                );
            }
        }
    }

    /**
     * Create secure configuration with API key authentication and TLS.
     * <p>
     * Recommended for production deployments.
     *
     * @param apiKey API key for authentication (required)
     * @return Secure configuration with TLS enabled
     */
    public static RenderingServerConfig secureDefaults(String apiKey) {
        var config = new RenderingServerConfig(
            7090,                                      // Production port
            List.of(),                                 // No upstreams by default
            4,                                         // 2^4 = 16 regions per axis
            SecurityConfig.secure(apiKey, true),       // Secure with TLS enabled
            CacheConfig.defaults(),                    // 256 MB cache
            BuildConfig.defaults(),                    // Default build params
            10_000,                                    // Max 10k entities per region
            StreamingConfig.defaults(),                // Default streaming config
            PerformanceConfig.defaults(),              // Default performance config
            0.0f,                                      // worldMin: origin
            1024.0f                                    // worldMax: default world size
        );
        config.validate();  // Ensure valid
        return config;
    }

    /**
     * Create default configuration for development.
     *
     * @deprecated Use secureDefaults(apiKey) for production or testing() for tests
     */
    @Deprecated(since = "2026-02-14")
    public static RenderingServerConfig defaults() {
        return new RenderingServerConfig(
            7090,                        // Production port
            List.of(),                   // No upstreams by default
            4,                           // 2^4 = 16 regions per axis = 4096 regions total
            SecurityConfig.permissive(), // No authentication
            CacheConfig.defaults(),      // 256 MB cache
            BuildConfig.defaults(),      // Default build params
            10_000,                      // Max 10k entities per region
            StreamingConfig.defaults(),  // Default streaming config
            PerformanceConfig.defaults(), // Default performance config
            0.0f,                        // worldMin: origin
            1024.0f                      // worldMax: default world size
        );
    }

    /**
     * Create test configuration with dynamic port and small parameters.
     */
    public static RenderingServerConfig testing() {
        return new RenderingServerConfig(
            0,                           // Dynamic port
            List.of(),                   // No upstreams by default
            2,                           // 2^2 = 4 regions per axis = 64 regions (fast tests)
            SecurityConfig.permissive(), // Permissive for tests
            CacheConfig.testing(),       // 16 MB cache
            BuildConfig.testing(),       // Small build params
            1_000,                       // Lower limit for tests (1k per region)
            StreamingConfig.testing(),   // Test streaming config
            PerformanceConfig.testing(), // Test performance config
            0.0f,                        // worldMin: origin
            1024.0f                      // worldMax: default world size
        );
    }
}
