// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.examples.benchmarks;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.distributed.network.GrpcBubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The migration benchmark's two halves, connected in memory: what one sends the other holds, and what arrives stays
 * (Luciferase-8znoq.64).
 */
@Timeout(60)
class SimpleMigrationNodeTest {

    private static final CompletableFuture<Boolean> SENT    = CompletableFuture.completedFuture(true);
    private static final CompletableFuture<Boolean> REFUSED = CompletableFuture.completedFuture(false);

    /** Enough ids that any folding of them into a small space collides. */
    private static final int COUNT = 2_000;

    private final List<EnhancedBubble> bubbles = new ArrayList<>();

    @AfterEach
    void tearDown() {
        bubbles.forEach(EnhancedBubble::close);
    }

    private SimpleMigrationNode.Half half(boolean lower) {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        bubbles.add(bubble);
        return new SimpleMigrationNode.Half(bubble, UUID.randomUUID(), lower);
    }

    @Test
    void everyEntitySentIsHeldByTheOtherNodeUnderItsOwnId() {
        var lower = half(true);
        var upper = half(false);
        lower.spawn(COUNT);
        var spawned = lower.ids();
        assertEquals(COUNT, spawned.size());

        var departed = 0;
        for (int tick = 0; tick < 30; tick++) { // 5 units at 0.25 a tick: all have crossed by the 21st
            departed += lower.step(event -> {
                upper.arrive(event);
                return SENT;
            });
        }

        assertEquals(COUNT, departed);
        assertEquals(spawned, upper.ids(), "Every entity sent must be held, under the id it left with");
    }

    @Test
    void anEntitysRecordCarriesTheVelocityItMovesWith() {
        var half = half(true);
        var bubble = bubbles.getLast();
        half.spawn(1);

        half.step(event -> SENT);

        var record = bubble.getAllEntityRecords().getFirst();
        assertEquals(new Vector3f(25f, 0f, 0f), record.velocity(), "heading for the boundary at the node's speed");
    }

    @Test
    void anEntityKeepsItsIdOnTheWayBack() {
        var lower = half(true);
        var upper = half(false);
        lower.spawn(100);
        var spawned = lower.ids();
        // To the far wall and back again: long enough for every entity to cross twice
        var backHome = new HashSet<String>();
        for (int tick = 0; tick < 450; tick++) {
            lower.step(event -> {
                upper.arrive(event);
                return SENT;
            });
            upper.step(event -> {
                lower.arrive(event);
                backHome.add(event.getEntityId().toString());
                return SENT;
            });
        }

        assertEquals(spawned, backHome, "The same entities must come back");
    }

    @Test
    void anArrivalStaysOnEitherNode() {
        for (var lowerReceives : new boolean[] { true, false }) {
            var sender = half(!lowerReceives);
            var receiver = half(lowerReceives);
            sender.spawn(1);
            for (int tick = 0; tick < 30; tick++) {
                sender.step(event -> {
                    receiver.arrive(event);
                    return SENT;
                });
            }
            assertEquals(1, receiver.ids().size(), "lower receives: " + lowerReceives);

            var arrivedAt = receiver.positions().getFirst().x;
            for (int tick = 0; tick < 8; tick++) {
                assertEquals(0, receiver.step(event -> SENT),
                             "An arrival must not leave at once; lower receives: " + lowerReceives);
            }
            var x = receiver.positions().getFirst().x;
            assertTrue(Math.abs(x - 50f) > Math.abs(arrivedAt - 50f),
                       "An arrival heads away from the boundary: " + arrivedAt + " to " + x);
        }
    }

    @Test
    void entitiesSpawnInsideTheirOwnRegionAndSpreadOverIt() {
        for (var lower : new boolean[] { true, false }) {
            var half = half(lower);

            half.spawn(COUNT);

            var positions = half.positions();
            assertTrue(positions.stream().allMatch(p -> lower ? p.x <= 50f : p.x >= 50f), "x in region: " + lower);
            assertTrue(positions.stream().allMatch(p -> p.y >= 0f && p.y <= 100f), "y inside the world: " + lower);
            assertEquals(100, positions.stream().map(p -> p.y + "," + p.z).distinct().count(),
                         "Spread over the 10 by 10 face, not piled on its edge: " + lower);
            assertEquals(0, half.step(event -> SENT), "Nothing has crossed after one tick: " + lower);
        }
    }

    @Test
    void anEntityThatCannotBeSentIsKept() {
        var half = half(true);
        half.spawn(10);

        for (int tick = 0; tick < 30; tick++) {
            assertEquals(0, half.step(event -> REFUSED), "Nothing departs when nothing can be sent");
        }

        assertEquals(10, half.ids().size());
    }

    @Test
    void anEntityWhoseSendFailsLaterIsHeldAndSentAgain() {
        var half = half(true);
        half.spawn(3);
        var spawned = half.ids();
        var outcomes = new ArrayList<CompletableFuture<Boolean>>();
        Function<EntityDepartureEvent, CompletableFuture<Boolean>> send = event -> {
            var outcome = new CompletableFuture<Boolean>();
            outcomes.add(outcome);
            return outcome;
        };
        for (int tick = 0; tick < 30; tick++) {
            assertEquals(0, half.step(send), "Nothing has departed until a send is known to have succeeded");
        }
        assertEquals(3, outcomes.size(), "Each is sent once while its outcome is unknown");
        assertEquals(spawned, half.ids(), "and is still held");

        outcomes.forEach(outcome -> outcome.complete(false));
        outcomes.clear();
        half.step(send);
        half.step(send);

        assertEquals(3, outcomes.size(), "A failed send is tried again");
        outcomes.forEach(outcome -> outcome.complete(true));
        assertEquals(3, half.step(send), "and counts once it succeeds");
        assertEquals(Set.of(), half.ids());
    }

    /** Sends the lower half's one entity, then has the other node send it back while that send is unanswered. */
    private static void sendReturnAndSendAgain(SimpleMigrationNode.Half half, List<CompletableFuture<Boolean>> outcomes,
                                               Function<EntityDepartureEvent, CompletableFuture<Boolean>> send) {
        var sent = new ArrayList<EntityDepartureEvent>();
        Function<EntityDepartureEvent, CompletableFuture<Boolean>> recording = event -> {
            sent.add(event);
            return send.apply(event);
        };
        for (int tick = 0; tick < 30 && outcomes.isEmpty(); tick++) {
            half.step(recording);
        }
        assertEquals(1, outcomes.size(), "Sent once");

        half.arrive(sent.getFirst());
        for (int tick = 0; tick < 1_000 && outcomes.size() < 2; tick++) { // to the far wall and back
            half.step(recording);
        }
        assertEquals(2, outcomes.size(), "Sent a second time");
    }

    @Test
    void aLateSuccessOfAnEarlierSendDoesNotGiveUpTheEntity() {
        var half = half(true);
        half.spawn(1);
        var spawned = half.ids();
        var outcomes = new ArrayList<CompletableFuture<Boolean>>();
        Function<EntityDepartureEvent, CompletableFuture<Boolean>> send = event -> {
            var outcome = new CompletableFuture<Boolean>();
            outcomes.add(outcome);
            return outcome;
        };
        sendReturnAndSendAgain(half, outcomes, send);

        outcomes.get(0).complete(true);
        outcomes.get(1).complete(false);
        half.step(send);

        assertEquals(spawned, half.ids(), "The second send failed, so the entity is still this node's");
    }

    @Test
    void aLateFailureOfAnEarlierSendDoesNotMakeASecondCopy() {
        var half = half(true);
        half.spawn(1);
        var outcomes = new ArrayList<CompletableFuture<Boolean>>();
        Function<EntityDepartureEvent, CompletableFuture<Boolean>> send = event -> {
            var outcome = new CompletableFuture<Boolean>();
            outcomes.add(outcome);
            return outcome;
        };
        sendReturnAndSendAgain(half, outcomes, send);

        outcomes.get(0).complete(false);
        outcomes.get(1).complete(true);

        assertEquals(1, half.step(send));
        assertEquals(Set.of(), half.ids(), "The other node took the second send");
    }

    @Test
    void anEntityThatHasComeBackIsNotPutBackOverItself() {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        bubbles.add(bubble);
        var entityId = UUID.randomUUID().toString();
        var departedFrom = new Point3f(50f, 5f, 5f);
        var arrivedAt = new Point3f(45f, 60f, 70f);
        bubble.addEntity(entityId, departedFrom, EntityType.PREY);
        var departures = new Departures(bubble);
        var sent = new CompletableFuture<Boolean>();
        departures.depart(entityId, departedFrom, sent);
        bubble.addEntity(entityId, arrivedAt, EntityType.PREY); // the other node sends it back before it answers

        sent.complete(false);
        departures.settle();

        assertEquals(1, bubble.queryRange(arrivedAt, 1f).size(), "It is still found where it arrived");
    }

    @Test
    void aSendRefusedOnTheSpotNeverTakesTheEntityOutOfTheWorld() {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        bubbles.add(bubble);
        var entityId = UUID.randomUUID().toString();
        var position = new Point3f(50f, 5f, 5f);
        bubble.addEntity(entityId, position, EntityType.PREY);

        new Departures(bubble).depart(entityId, position, REFUSED);

        assertTrue(bubble.hasEntity(entityId));
    }

    /** Over real gRPC: nobody listens at the peer's port, so every send fails after its retries. */
    @Test
    void anEntitySentToADeadPeerIsNotLost() throws Exception {
        var half = half(true);
        half.spawn(3);
        var spawned = half.ids();
        var peer = UUID.randomUUID();
        try (var channel = channel()) {
            channel.registerNode(peer, "localhost:" + closedPort());
            var outcomes = new ArrayList<CompletableFuture<Boolean>>();
            for (int tick = 0; tick < 30 && outcomes.size() < 3; tick++) {
                half.step(event -> {
                    var outcome = channel.sendEntityDepartureConfirmed(peer, event);
                    outcomes.add(outcome);
                    return outcome;
                });
            }
            assertEquals(3, outcomes.size());
            for (var outcome : outcomes) {
                assertFalse(outcome.get(30, TimeUnit.SECONDS), "Nobody received it");
            }

            assertEquals(0, half.step(event -> REFUSED));
            assertEquals(spawned, half.ids(), "The entities are still held");
        }
    }

    /** A send succeeds only when the peer has taken the entity: a peer with nothing listening has not. */
    @Test
    void aSendSucceedsOnlyIfThePeerTakesTheEntity() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(GrpcBubbleNetworkChannel.class);
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        logger.addAppender(logged);
        try (var sender = channel(); var receiver = channel()) {
            var peer = UUID.randomUUID();
            sender.registerNode(peer, receiver.getLocalAddress());
            var event = new EntityDepartureEvent(UUID.randomUUID(), UUID.randomUUID(), peer,
                                                 EntityMigrationState.MIGRATING_OUT, 1L);

            assertFalse(sender.sendEntityDepartureConfirmed(peer, event).get(30, TimeUnit.SECONDS),
                        "No departure listener: the entity went nowhere");
            assertTrue(logged.list.stream().anyMatch(line -> line.getLevel() == Level.ERROR
                                                             && line.getFormattedMessage().startsWith("Failed to send")),
                       "A refusal must reach the line the scaling drivers look for: " + logged.list);

            receiver.setEntityDepartureListener((source, departure) -> {
            });
            assertTrue(sender.sendEntityDepartureConfirmed(peer, event).get(30, TimeUnit.SECONDS));
        } finally {
            logger.detachAppender(logged);
        }
    }

    private static GrpcBubbleNetworkChannel channel() {
        var channel = new GrpcBubbleNetworkChannel(true);
        channel.initialize(UUID.randomUUID(), "localhost:0");
        return channel;
    }

    private static int closedPort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
