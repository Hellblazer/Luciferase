/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Two request checks that depend on headers a client controls (Luciferase-x1was): the address a request counts
 * against in the rate and lockout limiters, and whether a WebSocket upgrade may come from the page that sent it.
 * <p>
 * Behind a reverse proxy the peer address is the proxy's, so every client shares one lockout. {@code X-Forwarded-For}
 * names the real client but any client can send it, so it is read only when the direct peer is one of the configured
 * trusted proxies, and then from the right: the last entry the trusted proxy appended is the one it saw.
 * <p>
 * Stateless apart from the proxy set; thread-safe.
 */
final class ClientAddresses {
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:.]+");

    private final Set<String> trusted;

    ClientAddresses(Collection<String> trustedProxies) {
        var normalized = new HashSet<String>();
        for (var address : trustedProxies) {
            normalized.add(normalize(address));
        }
        trusted = Set.copyOf(normalized);
    }

    /**
     * The canonical text of an IP address literal, or null when {@code text} is not one. Names are never resolved,
     * so no lookup happens on a request path.
     */
    static String normalize(String text) {
        if (text == null) {
            return null;
        }
        var candidate = text.trim();
        var literal = IPV4.matcher(candidate).matches() || (candidate.indexOf(':') >= 0 && IPV6.matcher(candidate).matches());
        if (!literal) {
            return null;
        }
        try {
            return InetAddress.getByName(candidate).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /**
     * The address a request counts against: the right-most {@code X-Forwarded-For} entry that is not itself a
     * trusted proxy when the direct peer is a trusted proxy, otherwise the direct peer. A header that does not parse
     * is ignored in full, so a trusted proxy never lets a client name its own address with garbage.
     */
    String clientAddress(String peer, String forwardedFor) {
        if (trusted.isEmpty() || forwardedFor == null || forwardedFor.isBlank() || !trusted.contains(normalize(peer))) {
            return peer;
        }
        var entries = forwardedFor.split(",");
        for (var i = entries.length - 1; i >= 0; i--) {
            var entry = normalize(entries[i]);
            if (entry == null) {
                return peer;
            }
            if (!trusted.contains(entry)) {
                return entry;
            }
        }
        return peer;
    }

    /**
     * Whether a WebSocket upgrade carrying {@code origin} may proceed. A request with no Origin header is a
     * non-browser client and always may. Otherwise:
     * <ul>
     *   <li>an origin in {@code listed} may;</li>
     *   <li>on a server with no API key, only a loopback origin ({@code localhost} or a loopback address) may,
     *       because a page in a local browser can otherwise reach a server that has no other protection;</li>
     *   <li>on a server with a key and an empty list, any origin may: the single-use ticket is the credential and a
     *       page that cannot read the ticket response cannot get one;</li>
     *   <li>on a server with a key and a list, an unlisted origin may only if it is the host the request names
     *       (same origin behind a reverse proxy).</li>
     * </ul>
     */
    static boolean permitsUpgrade(String origin, String hostHeader, Set<String> listed, boolean keyless) {
        if (origin == null || listed.contains(origin)) {
            return true;
        }
        if (keyless) {
            return isLoopbackOrigin(origin);
        }
        if (listed.isEmpty()) {
            return true;
        }
        var authority = authority(origin);
        return authority != null && hostHeader != null && authority.equalsIgnoreCase(hostHeader.trim());
    }

    private static boolean isLoopbackOrigin(String origin) {
        try {
            var uri = URI.create(origin);
            var scheme = uri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            var host = uri.getHost();
            if (host == null) {
                return false;
            }
            if (host.equalsIgnoreCase("localhost")) {
                return true;
            }
            var bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            var literal = normalize(bare);
            return literal != null && InetAddress.getByName(literal).isLoopbackAddress();
        } catch (IllegalArgumentException | UnknownHostException e) {
            return false;   // "null", a malformed value or a port-less nonsense origin is not loopback
        }
    }

    private static String authority(String origin) {
        try {
            var uri = URI.create(origin);
            return uri.getRawAuthority();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
