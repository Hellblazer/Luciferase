/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.common.time.Clock;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;

/**
 * Tickets that let browsers into a world until a certain time. A ticket is that time and a signature made with a key that
 * all camera servers of the world have, so each can check a ticket without asking the one that made it. Whoever has the
 * ticket can use it and pass it on, as often as they like: it belongs in a link that is handed to people. A single
 * ticket can't be taken back, but a new key ends them all.
 *
 * @author hal.hildebrand
 */
public final class CameraTickets {

    /** A shorter key could be guessed from a ticket. */
    static final int KEY_BYTES = 32;

    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;
    private final Clock         clock;

    public CameraTickets(byte[] key, Clock clock) {
        if (key.length < KEY_BYTES) {
            throw new IllegalArgumentException("the key for tickets has " + key.length + " bytes, and needs " + KEY_BYTES);
        }
        this.key = new SecretKeySpec(key, ALGORITHM);
        this.clock = clock;
    }

    /** With the text in {@code file} as the key. White space around it does not count. */
    public static CameraTickets of(Path file, Clock clock) throws IOException {
        return new CameraTickets(Files.readString(file).strip().getBytes(StandardCharsets.UTF_8), clock);
    }

    /** A ticket that is valid for this long from now. */
    public String issue(Duration validity) {
        var until = Long.toString(clock.currentTimeMillis() / 1000 + validity.toSeconds());
        return until + "." + sign(until);
    }

    boolean valid(String ticket) {
        int dot = ticket == null ? -1 : ticket.indexOf('.');
        if (dot < 0) {
            return false;
        }
        var until = ticket.substring(0, dot);
        if (!MessageDigest.isEqual(sign(until).getBytes(StandardCharsets.UTF_8), ticket.substring(dot + 1).getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        // Signed, so it is a number.
        return clock.currentTimeMillis() / 1000 < Long.parseLong(until);
    }

    private String sign(String until) {
        try {
            var mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(("camera until " + until).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Prints a new ticket. The arguments are the file with the key, and for how many hours the ticket is valid. */
    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !args[1].matches("[1-9]\\d{0,5}")) {
            System.err.println("Usage: CameraTickets <file with the key> <hours>");
            System.exit(2);
            return;
        }
        System.out.println(of(Path.of(args[0]), Clock.system()).issue(Duration.ofHours(Integer.parseInt(args[1]))));
    }
}
