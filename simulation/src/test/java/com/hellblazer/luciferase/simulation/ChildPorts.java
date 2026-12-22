/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Port exchange between child JVMs that talk to each other: each binds port 0, prints {@code LISTENING <port>} and
 * reads {@code PEER <port>} from stdin. No port is chosen before it is bound, so nothing can take it in between.
 *
 * @author hal.hildebrand
 */
public final class ChildPorts {

    private static final Pattern LISTENING = Pattern.compile("LISTENING (\\d+)");

    private ChildPorts() {
    }

    /**
     * Wait for two children to be listening, then give each the other's port. Their stdin stays open.
     *
     * @param timeout the longest to wait for each child, a hang guard
     */
    public static void introduce(Process first, Path firstLog, Process second, Path secondLog, Duration timeout)
    throws IOException, InterruptedException {
        var firstPort = listeningPort(first, firstLog, timeout);
        var secondPort = listeningPort(second, secondLog, timeout);
        sendPeer(first, secondPort);
        sendPeer(second, firstPort);
    }

    /**
     * For a child: the peer's port, from the next line of stdin.
     */
    public static int readPeerPort(BufferedReader in) throws IOException {
        var line = in.readLine();
        if (line == null || !line.startsWith("PEER ")) {
            throw new IOException("Expected PEER <port> on stdin, got: " + line);
        }
        return Integer.parseInt(line.substring("PEER ".length()).trim());
    }

    private static int listeningPort(Process child, Path log, Duration timeout)
    throws IOException, InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var alive = child.isAlive(); // before the read, so a child that printed and exited is still read
            var match = LISTENING.matcher(Files.readString(log));
            if (match.find()) {
                return Integer.parseInt(match.group(1));
            }
            if (!alive || System.nanoTime() > deadline) {
                throw new AssertionError("Child " + (alive ? "did not report its port in " + timeout
                                                           : "exited before reporting its port") + "; log:\n"
                                         + Files.readString(log));
            }
            Thread.sleep(50);
        }
    }

    private static void sendPeer(Process child, int port) throws IOException {
        var out = child.getOutputStream();
        out.write(("PEER " + port + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
