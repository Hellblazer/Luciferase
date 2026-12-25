// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.distributed.network;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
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
import java.util.concurrent.CopyOnWriteArrayList;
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

        var departure = departure();

        assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure)));

        // A refused departure is not remembered: sent again, it may be taken
        receiver.setEntityDepartureListener((source, arrived) -> {
        });
        assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure)));
    }

    /** The sender's deadline runs out while the listener has the entity: the retry must not hand it over again. */
    @Test
    void aRetryOfADepartureStillInTheListenerIsAnsweredFromTheFirstCall() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        var held = new CopyOnWriteArrayList<UUID>();
        var repeated = new CountDownLatch(1);
        receiver.setEntityDepartureListener((source, arrived) -> {
            held.add(arrived.getEntityId());
            if (held.size() > 1) {
                repeated.countDown();
            }
            await(release);
        });

        try (var watch = onLog("repeated: answering from the first call", repeated)) {
            var sent = sender.sendEntityDepartureConfirmed(peer, departure());
            assertTrue(repeated.await(30, TimeUnit.SECONDS), "The retry reaches the peer");
            release.countDown();

            assertTrue(answer(sent));
            assertEquals(1, held.size(), "One call, one copy");
        }
    }

    @Test
    void aDepartureTakenIsRememberedForTheRedeliveryWindowAndThenForgotten() throws Exception {
        var clock = new TestClock(1_000L);
        var sender = channel();
        var receiver = peerChannel(sender);
        receiver.setClock(clock);
        var calls = new AtomicInteger();
        receiver.setEntityDepartureListener((source, arrived) -> calls.incrementAndGet());
        var departure = departure();
        assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure)));

        clock.advance(29_999);
        assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure)));
        assertEquals(1, calls.get(), "Still remembered");

        clock.advance(1);
        assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure)));
        assertEquals(2, calls.get(), "Forgotten");
    }

    /** The same entity leaving the same bubble again is another departure, not a retry of the first. */
    @Test
    void aLaterDepartureOfTheSameEntityIsDeliveredAgain() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        var stamps = new CopyOnWriteArrayList<Long>();
        receiver.setEntityDepartureListener((source, arrived) -> stamps.add(arrived.getLamportClock()));
        var entity = UUID.randomUUID();
        var source = UUID.randomUUID();

        for (long stamp = 1; stamp <= 2; stamp++) {
            var departure = new EntityDepartureEvent(entity, source, peer, EntityMigrationState.MIGRATING_OUT, stamp);
            assertTrue(answer(sender.sendEntityDepartureConfirmed(peer, departure)));
        }

        assertEquals(List.of(1L, 2L), stamps);
    }

    @Test
    void departuresRefusedFromOnePeerAreReportedOncePerInterval() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        receiver.setClock(new TestClock(1_000L));
        receiver.setEntityDepartureListener((source, arrived) -> {
            throw new IllegalStateException("cannot take it");
        });
        var departure = departure();
        var logged = capture();
        try {
            for (int i = 0; i < 3; i++) {
                assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure)));
            }

            assertEquals(1, errors(logged).stream().filter(line -> line.startsWith("Error dispatching")).count(),
                         "" + errors(logged));
            receiver.close();
            assertTrue(errors(logged).contains("Departures from " + departure.getSourceBubbleId()
                                               + ": 2 more not taken since the last report"), "" + errors(logged));
        } finally {
            release(logged);
        }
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
        // The retry queues behind this and never runs
        sender.retryScheduler.execute(() -> await(release));
        var failed = new CountDownLatch(1);

        try (var watch = onLog("Transient failure sending", failed)) {
            var sent = sender.sendEntityDepartureConfirmed(peer, departure());
            assertTrue(failed.await(30, TimeUnit.SECONDS), "The first attempt fails");
            sender.close();

            assertFalse(answer(sent));
        }
    }

    @Test
    void aClosedChannelSendsNothing() throws Exception {
        var sender = channel();
        var receiver = peerChannel(sender);
        var taken = new AtomicInteger();
        receiver.setEntityDepartureListener((source, departure) -> taken.incrementAndGet());
        sender.close();
        var said = new CountDownLatch(1);

        try (var watch = onLog("Channel closed: departure to node " + peer, said)) {
            assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
            assertFalse(sender.sendEntityDeparture(peer, departure()));
        }
        assertEquals(0, taken.get());
        assertEquals(0, said.getCount(), "It says the channel is closed, not that the node is unreachable");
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

    /** The scaling drivers look for this line. A warning before it, in the same instant, must not hold it back. */
    @Test
    void aSendThatIsGivenUpIsReportedAsAFailureToSend() throws Exception {
        var sender = channel();
        sender.setClock(new TestClock(1_000L));
        sender.registerNode(peer, "localhost:" + closedPort());
        var logged = capture();
        try {
            assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));

            assertEquals(1, errors(logged).size(), "" + errors(logged));
            assertTrue(errors(logged).getFirst().startsWith("Failed to send"), errors(logged).getFirst());
            assertTrue(errors(logged).getFirst().contains("after 4 attempt(s)"), errors(logged).getFirst());
        } finally {
            release(logged);
        }
    }

    @Test
    void closingSaysWhatWasStillHeldBack() throws Exception {
        var sender = channel();
        sender.setClock(new TestClock(1_000L));
        peerChannel(sender); // nothing listens there
        var logged = capture();
        try {
            for (int i = 0; i < 3; i++) {
                assertFalse(answer(sender.sendEntityDepartureConfirmed(peer, departure())));
            }

            sender.close();

            assertEquals("Sending to " + peer + ": 2 more errors since the last report", errors(logged).getLast());
        } finally {
            release(logged);
        }
    }

    @Test
    void refusalsByOnePeerAreReportedOncePerInterval() throws Exception {
        var clock = new TestClock(1_000L);
        var sender = channel();
        sender.setClock(clock);
        peerChannel(sender); // nothing listens there
        var logged = capture();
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
            release(logged);
        }
    }

    private static ListAppender<ILoggingEvent> capture() {
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        channelLogger().addAppender(logged);
        return logged;
    }

    private static void release(ListAppender<ILoggingEvent> logged) {
        channelLogger().detachAppender(logged);
    }

    private static Logger channelLogger() {
        return (Logger) LoggerFactory.getLogger(GrpcBubbleNetworkChannel.class);
    }

    /** Counts {@code seen} down when the channel logs a line that holds {@code text}, until closed. */
    private static AutoCloseable onLog(String text, CountDownLatch seen) {
        var logger = channelLogger();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent line) {
                if (line.getFormattedMessage().contains(text)) {
                    seen.countDown();
                }
            }
        };
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
        return () -> logger.detachAppender(appender);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        peerChannel(sender).setEntityDepartureListener((source, departure) -> await(release));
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
