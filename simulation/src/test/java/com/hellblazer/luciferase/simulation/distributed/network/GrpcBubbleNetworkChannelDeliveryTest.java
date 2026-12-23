// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.distributed.network;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a sender is told about a departure, over real gRPC: yes only when a listener at the peer has taken it, and an
 * answer in every case, also when the send or the channel gives up (Luciferase-8znoq.72).
 */
@Timeout(60)
class GrpcBubbleNetworkChannelDeliveryTest {

    private final List<GrpcBubbleNetworkChannel> channels = new ArrayList<>();
    private final CountDownLatch                 release  = new CountDownLatch(1);
    private final UUID                           peer     = UUID.randomUUID();

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        for (var channel : channels) {
            channel.close();
        }
    }

    @Test
    void aListenerThatThrowsHasNotTakenTheEntity() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        receiver.setEntityDepartureListener((source, departure) -> {
            throw new IllegalStateException("cannot take it");
        });

        assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
    }

    @Test
    void closeAnswersASendThePeerHasNotAnswered() throws Exception {
        var sender = channel();
        hanging(sender);
        var sent = sender.sendEntityDepartureConfirmed(peer, departure());
        assertFalse(sent.isDone(), "The peer has not answered");

        sender.close();

        assertFalse(answer(sent));
    }

    @Test
    void closeAnswersASendThatIsStillBeingRetried() throws Exception {
        var sender = channel();
        sender.registerNode(peer, "localhost:" + closedPort());
        var sent = sender.sendEntityDepartureConfirmed(peer, departure());

        sender.close();

        assertFalse(answer(sent));
    }

    @Test
    void aClosedChannelSendsNothing() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        var taken = new AtomicInteger();
        receiver.setEntityDepartureListener((source, departure) -> taken.incrementAndGet());
        sender.close();

        assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
        assertFalse(sender.sendEntityDeparture(peer, departure()));
        assertEquals(0, taken.get());
    }

    @Test
    void aSendToANodeThatIsNotRegisteredIsAnsweredNo() throws Exception {
        var sender = channel();

        assertFalse(sender.sendEntityDepartureConfirmed(UUID.randomUUID(), departure()).get(1, TimeUnit.SECONDS));
    }

    @Test
    void aSendThatCannotBeDispatchedIsAnsweredNo() throws Exception {
        var sender = channel();
        sender.registerNode(peer, "no port here");

        assertFalse(sender.sendEntityDepartureConfirmed(peer, departure()).get(1, TimeUnit.SECONDS));
    }

    @Test
    void aRetryThatCannotBeScheduledIsAnsweredNo() throws Exception {
        var sender = channel();
        sender.registerNode(peer, "localhost:" + closedPort());
        sender.retryScheduler.shutdownNow();

        assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
    }

    @Test
    void aRetryThatCannotBeMadeIsAnsweredNo() throws Exception {
        var sender = channel();
        hanging(sender);
        var sent = sender.sendEntityDepartureConfirmed(peer, departure());

        // The address goes, then the call in flight is cut off: the retry finds no one to send to
        sender.nodeAddresses.remove(peer);
        sender.remoteChannels.remove(peer).shutdownNow();

        assertFalse(answer(sent));
    }

    @Test
    void anUnreachableNodeIsTriedAgainAndIsReachableOnceItAnswers() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        receiver.setEntityDepartureListener((source, departure) -> {
        });
        unreachable(sender);

        assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
        assertTrue(sender.isNodeReachable(peer));
    }

    @Test
    void anUnreachableNodeIsTriedOncePerInterval() throws Exception {
        var clock = new TestClock(1_000L);
        var sender = channel();
        sender.setClock(clock);
        hanging(sender);
        unreachable(sender);

        assertTrue(sender.sendEntityDeparture(peer, departure()), "The first try is let through");
        assertFalse(sender.sendEntityDeparture(peer, departure()), "Not another at once");
        clock.advance(999);
        assertFalse(sender.sendEntityDeparture(peer, departure()), "Nor within the interval");
        clock.advance(1);
        assertTrue(sender.sendEntityDeparture(peer, departure()), "One more after it");
    }

    @Test
    void refusalsByOnePeerAreReportedOncePerInterval() throws Exception {
        var clock = new TestClock(1_000L);
        var sender = channel();
        sender.setClock(clock);
        peerChannel(sender); // nothing listens there
        var logger = (Logger) LoggerFactory.getLogger(GrpcBubbleNetworkChannel.class);
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        logger.addAppender(logged);
        try {
            for (int i = 0; i < 3; i++) {
                assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
            }
            assertEquals(1, errors(logged).size(), "" + errors(logged));

            clock.advance(5_000);
            assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));

            assertEquals(2, errors(logged).size(), "" + errors(logged));
            assertTrue(errors(logged).get(1).startsWith("Failed to send"), errors(logged).get(1));
            assertTrue(errors(logged).get(1).endsWith("(2 more since the last report)"), errors(logged).get(1));
        } finally {
            logger.detachAppender(logged);
        }
    }

    private static List<String> errors(ListAppender<ILoggingEvent> logged) {
        return List.copyOf(logged.list)
                   .stream()
                   .filter(line -> line.getLevel() == Level.ERROR)
                   .map(ILoggingEvent::getFormattedMessage)
                   .toList();
    }

    private GrpcBubbleNetworkChannel channel() {
        var channel = new GrpcBubbleNetworkChannel(true);
        channel.initialize(UUID.randomUUID(), "localhost:0");
        channels.add(channel);
        return channel;
    }

    private GrpcBubbleNetworkChannel peerChannel(GrpcBubbleNetworkChannel sender) {
        var receiver = channel();
        sender.registerNode(peer, receiver.getLocalAddress());
        return receiver;
    }

    /** A peer that takes a departure and does not answer until the test ends. */
    private void hanging(GrpcBubbleNetworkChannel sender) {
        peerChannel(sender).setEntityDepartureListener((source, departure) -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void unreachable(GrpcBubbleNetworkChannel sender) {
        sender.consecutiveFailures.put(peer, new AtomicInteger(GrpcBubbleNetworkChannel.UNREACHABLE_FAILURE_THRESHOLD));
        assertFalse(sender.isNodeReachable(peer));
    }

    private EntityDepartureEvent departure() {
        return new EntityDepartureEvent(UUID.randomUUID(), UUID.randomUUID(), peer, EntityMigrationState.MIGRATING_OUT,
                                        1L);
    }

    private static boolean answer(CompletableFuture<Boolean> sent) throws Exception {
        return sent.get(10, TimeUnit.SECONDS);
    }

    private static int closedPort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
