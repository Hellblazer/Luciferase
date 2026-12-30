/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.simulation.viz.render.ClientAddresses;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Which browsers a camera server lets in: with a ticket, if it asks for one, and as long as there is room, in all and for
 * one address. A browser that changes server has a connection to each for a while, so it counts once at both.
 * <p>
 * An IPv6 address counts together with all that share its first 64 bits, since one household or machine commonly has them all.
 *
 * @author hal.hildebrand
 */
public final class CameraDoor {

    /** Why a browser is not let in: the text it is told, and whether it is worth coming back. */
    enum Refusal {
        TICKET("ticket", false), FULL("full", true), ADDRESS("address", true);

        final String  reason;
        final boolean later;

        Refusal(String reason, boolean later) {
            this.reason = reason;
            this.later = later;
        }
    }

    private final int                  most;
    private final int                  mostEach;
    private final CameraTickets        tickets;
    private final ClientAddresses      addresses;
    /** By session: the address it counts for. */
    private final Map<String, String>  inside = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();

    /**
     * @param most     browsers in all
     * @param mostEach browsers with one address
     * @param tickets  checks tickets, or null to ask for none
     * @param proxies  addresses of the reverse proxies whose {@code X-Forwarded-For} is believed. Behind one that is not
     *                 listed, all browsers count as one address
     */
    public CameraDoor(int most, int mostEach, CameraTickets tickets, List<String> proxies) {
        if (most < 1 || mostEach < 1) {
            throw new IllegalArgumentException("no room for anyone: " + most + " in all, " + mostEach + " for one address");
        }
        this.most = most;
        this.mostEach = mostEach;
        this.tickets = tickets;
        for (var proxy : proxies) {
            if (ClientAddresses.normalize(proxy) == null) {
                throw new IllegalArgumentException("not the address of a proxy: \"" + proxy + "\"");
            }
        }
        this.addresses = new ClientAddresses(proxies);
    }

    /** Lets everyone in. */
    public static CameraDoor open() {
        return new CameraDoor(Integer.MAX_VALUE, Integer.MAX_VALUE, null, List.of());
    }

    /**
     * Whether this browser may come in. If so, it counts until it has left.
     *
     * @param ticket    what it showed, or null
     * @param peer      the address it connects from
     * @param forwarded its {@code X-Forwarded-For} lines joined with commas, or null
     * @return null if it is in
     */
    Refusal enter(String session, String ticket, String peer, String forwarded) {
        if (tickets != null && !tickets.valid(ticket)) {
            return Refusal.TICKET;
        }
        var address = household(addresses.clientAddress(peer, forwarded));
        synchronized (this) {
            if (inside.size() >= most) {
                return Refusal.FULL;
            }
            if (counts.getOrDefault(address, 0) >= mostEach) {
                return Refusal.ADDRESS;
            }
            inside.put(session, address);
            counts.merge(address, 1, Integer::sum);
            return null;
        }
    }

    /** Does nothing for one that is not in. */
    synchronized void leave(String session) {
        var address = inside.remove(session);
        if (address != null) {
            counts.computeIfPresent(address, (a, n) -> n == 1 ? null : n - 1);
        }
    }

    private static String household(String address) {
        var literal = ClientAddresses.normalize(address);
        if (literal == null) {
            return address;
        }
        var bytes = InetAddress.ofLiteral(literal).getAddress();
        return bytes.length == 4 ? literal : HexFormat.of().formatHex(Arrays.copyOf(bytes, 8));
    }
}
