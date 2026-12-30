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
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Request checks that depend on headers a client controls (Luciferase-x1was): the address a request counts against
 * in the rate and lockout limiters, whether a WebSocket upgrade may come from the page that sent it, and whether a
 * request names this machine in {@code Host}.
 * <p>
 * Behind a reverse proxy the peer address is the proxy's, so every client shares one lockout. {@code X-Forwarded-For}
 * names the real client but any client can send it, so it is read only when the direct peer is one of the configured
 * trusted proxies, and then from the right: the last entry is the one the nearest proxy appended. Callers pass every
 * {@code X-Forwarded-For} line joined with a comma, so a proxy that adds its own line instead of appending to the
 * client's is read the same way.
 * <p>
 * Nothing here resolves a name: an address is parsed with {@link InetAddress#ofLiteral(String)} after a shape check,
 * and a string that is not a literal is not an address. Stateless apart from the proxy set; thread-safe.
 */
public final class ClientAddresses {
    private static final Pattern IPV4_SHAPE = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6_SHAPE = Pattern.compile("[0-9a-fA-F:.]+");
    private static final int LOG_TEXT_MAX = 80;

    private final Set<String> trusted;

    public ClientAddresses(Collection<String> trustedProxies) {
        var normalized = new HashSet<String>();
        for (var address : trustedProxies) {
            normalized.add(normalize(address));
        }
        trusted = Set.copyOf(normalized);
    }

    /**
     * The canonical text of an IP address literal, or null when {@code text} is not one. IPv4 is the dotted quad of
     * four numbers and IPv6 the colon form without brackets or a zone, so {@code 10.0.0}, {@code 127.1},
     * {@code 2130706433}, {@code [::1]}, {@code fe80::1%eth0}, {@code 1.2.3.4:5678} and names are not literals.
     * Never resolves a name. An IPv4-mapped IPv6 address ({@code ::ffff:127.0.0.1}) is its IPv4 address.
     */
    public static String normalize(String text) {
        if (text == null) {
            return null;
        }
        var candidate = text.trim();
        var shaped = IPV4_SHAPE.matcher(candidate).matches()
                     || (candidate.indexOf(':') >= 0 && IPV6_SHAPE.matcher(candidate).matches());
        if (!shaped) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(candidate).getHostAddress();
        } catch (IllegalArgumentException e) {
            return null;   // 999.1.1.1, ab:cd
        }
    }

    /**
     * The address a request counts against: the right-most {@code forwardedFor} entry that is not itself a trusted
     * proxy when the direct peer is a trusted proxy, otherwise the direct peer. A peer that is not an address literal
     * (a scoped link-local address, an unexpected socket type) is never a trusted proxy. A header with an entry that
     * does not parse is ignored in full, so a trusted proxy never lets a client name its own address with garbage.
     */
    public String clientAddress(String peer, String forwardedFor) {
        if (trusted.isEmpty() || forwardedFor == null || forwardedFor.isBlank()) {
            return peer;
        }
        var peerAddress = normalize(peer);
        if (peerAddress == null || !trusted.contains(peerAddress)) {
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
     * An origin is scheme, host and optional port. One with user info, a path, a query or a fragment is not an origin
     * a browser sends, and is never loopback. {@code ::ffff:127.0.0.1} is the loopback address and is admitted; an
     * upper-case scheme or a trailing dot on the host is refused.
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
        var uri = bareUri(origin);
        if (uri == null) {
            return false;
        }
        var scheme = uri.getScheme();
        return ("http".equals(scheme) || "https".equals(scheme)) && isLoopbackHost(uri.getHost());
    }

    /** The URI for {@code text}, or null when it does not parse or carries user info, a path, a query or a fragment. */
    private static URI bareUri(String text) {
        try {
            var uri = URI.create(text);
            if (uri.getRawUserInfo() != null || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether a host as {@link URI#getHost()} reports it ({@code localhost}, a name, or an IP literal with
     * brackets for IPv6) is {@code localhost} or a loopback address literal. Parsed, not matched by prefix or
     * substring: {@code localhost.evil.example} and {@code 127.0.0.1.evil.example} are names.
     */
    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        if (host.equalsIgnoreCase("localhost")) {
            return true;
        }
        var bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        var literal = normalize(bare);
        return literal != null && InetAddress.ofLiteral(literal).isLoopbackAddress();
    }

    /** The lower-case hosts of the given exact origins, for {@link #permitsHost}. Entries that do not parse are skipped. */
    static Set<String> hostsOf(Collection<String> origins) {
        var hosts = new HashSet<String>();
        for (var origin : origins) {
            var uri = bareUri(origin);
            if (uri != null && uri.getHost() != null) {
                hosts.add(uri.getHost().toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(hosts);
    }

    /**
     * Whether a request's {@code Host} header names this machine, for a server bound to a loopback address. A page
     * that points its own DNS name at 127.0.0.1 reaches the server with that name in {@code Host}, so the name must
     * be {@code localhost}, a loopback literal, or the host of a listed origin; anything else is refused. The header
     * is parsed as an authority (no user info, no path), never matched by prefix or substring. A request with no
     * {@code Host} header (HTTP/1.0) comes from a program, not a browser, and passes: a browser always sends one.
     */
    static boolean permitsHost(String hostHeader, Set<String> listedHosts) {
        if (hostHeader == null) {
            return true;
        }
        var uri = bareUri("http://" + hostHeader.trim());
        if (uri == null || uri.getHost() == null) {
            return false;
        }
        return isLoopbackHost(uri.getHost()) || listedHosts.contains(uri.getHost().toLowerCase(Locale.ROOT));
    }

    private static String authority(String origin) {
        var uri = bareUri(origin);
        return uri == null ? null : uri.getRawAuthority();
    }

    /**
     * {@code text} as one bounded line fit for a log: at most 80 characters, control characters replaced by
     * {@code ?}. A value a client chose (an Origin or Host header) goes through this before it is logged.
     */
    static String forLog(String text) {
        if (text == null) {
            return "-";
        }
        var bounded = text.length() > LOG_TEXT_MAX ? text.substring(0, LOG_TEXT_MAX) + "..." : text;
        var out = new StringBuilder(bounded.length());
        bounded.codePoints().forEach(c -> out.appendCodePoint(unprintable(c) ? '?' : c));
        return out.toString();
    }

    private static boolean unprintable(int codePoint) {
        var type = Character.getType(codePoint);
        return Character.isISOControl(codePoint) || type == Character.LINE_SEPARATOR
               || type == Character.PARAGRAPH_SEPARATOR || type == Character.FORMAT;
    }
}
