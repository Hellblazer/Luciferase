/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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


package com.hellblazer.luciferase.simulation.ghost;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Message;
import com.hellblazer.luciferase.simulation.von.MessageConverter;
import com.hellblazer.luciferase.simulation.von.Transport;
import com.hellblazer.luciferase.simulation.von.transport.VonWire;
import com.hellblazer.luciferase.simulation.von.transport.VonWireConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link P2PGhostChannel#sendBatch} over the real VoN wire format (Luciferase-irh): a batch larger than one frame
 * goes out as several frames and nothing is dropped for size, and a ghost the wire refuses is dropped alone, named,
 * with its cause. The transport below does what {@code SocketTransport} does: convert the message, write one
 * frame with {@link VonWire#writeFrame}, wrap an {@code IOException} in a {@code TransportException}, and hand
 * the decoded frame to the peer's handlers.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class P2PGhostChannelWireBatchTest {

    private static final P2PGhostChannel.ContentCodec<Object> STRING_CODEC = new P2PGhostChannel.ContentCodec<>() {
        @Override
        public String serialize(Object content) {
            return (String) content;
        }

        @Override
        public Object deserialize(String contentClass, String contentValue) {
            return contentValue;
        }
    };

    /** A transport that sends every message through VonWire and delivers it to the peer. */
    private static class WireTransport implements Transport {
        final UUID id;
        final List<Consumer<Message>> handlers = new CopyOnWriteArrayList<>();
        final List<Integer> frameSizes = new CopyOnWriteArrayList<>();
        volatile WireTransport peer;

        WireTransport(UUID id) {
            this.id = id;
        }

        @Override
        public void sendToNeighbor(UUID neighborId, Message message) throws TransportException {
            try {
                var out = new ByteArrayOutputStream();
                VonWire.writeFrame(out, MessageConverter.toTransport(message));
                var decoded = VonWire.readFrame(new ByteArrayInputStream(out.toByteArray()));
                frameSizes.add(out.size());
                var received = MessageConverter.fromTransport(decoded);
                for (var handler : peer.handlers) {
                    handler.accept(received);
                }
            } catch (IOException e) {
                throw new TransportException("Failed to send to " + neighborId, e);
            }
        }

        @Override
        public CompletableFuture<Message.Ack> sendToNeighborAsync(UUID neighborId, Message message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void onMessage(Consumer<Message> handler) {
            handlers.add(handler);
        }

        @Override
        public void removeMessageHandler(Consumer<Message> handler) {
            handlers.remove(handler);
        }

        @Override
        public Optional<MemberInfo> lookupMember(UUID memberId) {
            return Optional.empty();
        }

        @Override
        public MemberInfo routeToKey(TetreeKey<?> key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public UUID getLocalId() {
            return id;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private static final class Capture extends AppenderBase<ILoggingEvent> {
        final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

        @Override
        protected void append(ILoggingEvent event) {
            events.add(event);
        }
    }

    private WireTransport t1;
    private WireTransport t2;
    private Bubble bubble1;
    private Bubble bubble2;
    private P2PGhostChannel<StringEntityID, Object> sender;
    private P2PGhostChannel<StringEntityID, Object> receiver;
    private Capture warnings;
    private Logger channelLogger;

    @BeforeEach
    void setup() {
        t1 = new WireTransport(UUID.randomUUID());
        t2 = new WireTransport(UUID.randomUUID());
        t1.peer = t2;
        t2.peer = t1;
        bubble1 = new Bubble(t1.id, (byte) 10, 10, t1);
        bubble2 = new Bubble(t2.id, (byte) 10, 10, t2);
        bubble1.addEntity("e1", new Point3f(50, 50, 50), new Object());
        bubble2.addEntity("e2", new Point3f(55, 55, 50), new Object());
        bubble1.addNeighbor(bubble2.id());
        bubble2.addNeighbor(bubble1.id());
        sender = new P2PGhostChannel<>(bubble1, StringEntityID::new, STRING_CODEC);
        receiver = new P2PGhostChannel<>(bubble2, StringEntityID::new, STRING_CODEC);
        channelLogger = (Logger) LoggerFactory.getLogger(P2PGhostChannel.class);
        warnings = new Capture();
        warnings.setContext(channelLogger.getLoggerContext());
        warnings.start();
        channelLogger.addAppender(warnings);
    }

    @AfterEach
    void teardown() {
        channelLogger.detachAppender(warnings);
        sender.close();
        receiver.close();
        bubble1.close();
        bubble2.close();
    }

    private SimulationGhostEntity<StringEntityID, Object> ghost(String id, String content) {
        var pos = new Point3f(51, 51, 50);
        return new SimulationGhostEntity<>(
            new GhostEntityHalo<StringEntityID, Object>(new StringEntityID(id), content, pos,
                                                        new EntityBounds(pos, 0.5f), "tree-" + bubble1.id()),
            bubble1.id(), 1L, 1L, 1L);
    }

    @Test
    void aBatchOf2500GhostsGoesOutInThreeFramesAndAllArrive() throws Exception {
        var all = new ArrayList<SimulationGhostEntity<StringEntityID, Object>>();
        for (int i = 0; i < 2500; i++) {
            all.add(ghost("g-" + i, "v-" + i));
        }
        var received = new CopyOnWriteArrayList<SimulationGhostEntity<StringEntityID, Object>>();
        var frames = new CopyOnWriteArrayList<Integer>();
        var done = new CountDownLatch(3);
        receiver.onReceive((from, ghosts) -> {
            frames.add(ghosts.size());
            received.addAll(ghosts);
            done.countDown();
        });

        sender.sendBatch(bubble2.id(), all);

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(frames).containsExactly(1000, 1000, 500);
        assertThat(t1.frameSizes).hasSize(3);
        assertThat(received).hasSize(2500);
        assertThat(received.stream().map(g -> g.entityId().toDebugString()).distinct().count()).isEqualTo(2500L);
        assertThat(warnings.events.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN)))
            .as("nothing is dropped, so nothing is warned").isEmpty();
    }

    @Test
    void aFlushOfMoreThanTheFrameCapAlsoLosesNothing() throws Exception {
        for (int i = 0; i < 1500; i++) {
            sender.queueGhost(bubble2.id(), ghost("f-" + i, null));
        }
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var done = new CountDownLatch(2);
        receiver.onReceive((from, ghosts) -> {
            count.addAndGet(ghosts.size());
            done.countDown();
        });

        sender.flush(1L);

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(count.get()).isEqualTo(1500);
    }

    @Test
    void aChunkOverTheFrameSizeIsSplitSoOnlyTheGhostsThatCannotBeSentAreDropped() throws Exception {
        // Each of these ghosts carries 30,000 characters of content, the most the wire accepts is 32,768: eight fit
        // in a 256 KiB frame, nine do not, so a chunk of 40 is refused and split down until every frame fits.
        var all = new ArrayList<SimulationGhostEntity<StringEntityID, Object>>();
        for (int i = 0; i < 40; i++) {
            all.add(ghost("big-" + i, "x".repeat(30_000)));
        }
        all.add(20, ghost("too-big-\n" + "e".repeat(100), "y".repeat(VonWireConverter.MAX_CONTENT_CHARS + 1)));
        var count = new java.util.concurrent.atomic.AtomicInteger();
        receiver.onReceive((from, ghosts) -> count.addAndGet(ghosts.size()));

        sender.sendBatch(bubble2.id(), all);

        assertThat(count.get()).as("40 ghosts arrive; only the one the wire refuses is lost").isEqualTo(40);
        assertThat(t1.frameSizes.size()).as("the 40 went out as several frames").isGreaterThan(4);
        var dropped = warnings.events.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertThat(dropped).hasSize(1);
        var tooBig = dropped.get(0).getFormattedMessage();
        assertThat(tooBig).contains("Dropped ghost entityId=").contains("too-big-?");   // named; the control character is gone
        assertThat(tooBig).contains("ghost.contentValue is longer than " + VonWireConverter.MAX_CONTENT_CHARS);   // the cause
        assertThat(tooBig).doesNotContain("\n");
    }

    @Test
    void theWarnForAGhostTheWireRefusesIsLoggedForTheFirstAndEveryHundredth() {
        var refused = ghost("long-id-" + "i".repeat(400), null);
        for (int i = 0; i < 2 * P2PGhostChannel.REFUSED_WARN_EVERY + 5; i++) {
            sender.sendBatch(bubble2.id(), List.of(refused));
        }
        var warns = warnings.events.stream().filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(warns).as("the 1st, 100th and 200th of 205").hasSize(3);
        assertThat(warns.get(0)).contains("ghost.entityId is longer than 256 characters").contains("1 ghosts refused so far");
        assertThat(warns.get(1)).contains("100 ghosts refused so far");
        assertThat(warns.get(0).length()).as("the entity id is bounded").isLessThan(600);
    }

    @Test
    void aRuntimeExceptionFromTheTransportLosesOnlyThatChunkAndTheRestIsSent() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var flaky = new WireTransport(t1.id) {
            @Override
            public void sendToNeighbor(UUID neighborId, Message message) throws TransportException {
                if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("transport bug\nwith a second line");
                }
                super.sendToNeighbor(neighborId, message);
            }
        };
        flaky.peer = t2;
        var bubble = new Bubble(flaky.id, (byte) 10, 10, flaky);
        bubble.addNeighbor(bubble2.id());
        var channel = new P2PGhostChannel<StringEntityID, Object>(bubble, StringEntityID::new, STRING_CODEC);
        try {
            var all = new ArrayList<SimulationGhostEntity<StringEntityID, Object>>();
            for (int i = 0; i < 2500; i++) {
                all.add(ghost("g-" + i, null));
            }
            var count = new java.util.concurrent.atomic.AtomicInteger();
            receiver.onReceive((from, ghosts) -> count.addAndGet(ghosts.size()));

            channel.sendBatch(bubble2.id(), all);

            assertThat(calls.get()).as("all three chunks were tried").isEqualTo(3);
            assertThat(count.get()).as("the first chunk of 1000 is lost, the other 1500 arrive").isEqualTo(1500);
            var warns = warnings.events.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(1);
            assertThat(warns.get(0).getFormattedMessage()).contains("Failed to send 1000 ghosts")
                                                          .contains("IllegalStateException: transport bug?with")
                                                          .doesNotContain("\n");
        } finally {
            channel.close();
            bubble.close();
        }
    }

    @Test
    void aGhostQueuedWhileAFlushRunsIsSentExactlyOnce() throws Exception {
        int total = 20_000;
        var received = new CopyOnWriteArrayList<String>();
        receiver.onReceive((from, ghosts) -> ghosts.forEach(g -> received.add(g.entityId().toDebugString())));
        var producerDone = new java.util.concurrent.atomic.AtomicBoolean();
        var queued = new ArrayList<String>();
        var producer = new Thread(() -> {
            for (int i = 0; i < total; i++) {
                var g = ghost("q-" + i, null);
                queued.add("Entity[" + g.entityId().toDebugString() + "]");   // the receiver wraps the sent debug string
                sender.queueGhost(bubble2.id(), g);
            }
            producerDone.set(true);
        });
        producer.start();
        long bucket = 0;
        while (!producerDone.get()) {
            sender.flush(bucket++);   // flushes race with the producer's adds
        }
        producer.join(10_000);
        assertThat(producer.isAlive()).as("the producer finished within 10 s").isFalse();
        sender.flush(bucket);        // whatever the producer added after the last racing flush

        assertThat(received).as("no ghost is received twice").doesNotHaveDuplicates();
        assertThat(received).as("every queued ghost is received").containsExactlyInAnyOrderElementsOf(queued);
        assertThat(sender.getPendingCount(bubble2.id())).isZero();
    }

    @Test
    void aGhostThatCannotBeConvertedIsDroppedAloneAndTheFlushOfTheOtherNeighborsContinues() throws Exception {
        var failing = new P2PGhostChannel<StringEntityID, Object>(bubble1, StringEntityID::new,
                                                                  new P2PGhostChannel.ContentCodec<Object>() {
            @Override
            public String serialize(Object content) {
                if ("boom".equals(content)) {
                    throw new IllegalStateException("no codec for\n" + "x".repeat(50_000));
                }
                return (String) content;
            }

            @Override
            public Object deserialize(String contentClass, String contentValue) {
                return contentValue;
            }
        });
        try {
            var other = UUID.randomUUID();
            bubble1.addNeighbor(other);
            var received = new CopyOnWriteArrayList<String>();
            receiver.onReceive((from, ghosts) -> ghosts.forEach(g -> received.add(g.entityId().toDebugString())));
            for (var target : List.of(bubble2.id(), other)) {
                failing.queueGhost(target, ghost("bad-" + target, "boom"));
                failing.queueGhost(target, ghost("ok-" + target, "fine"));
            }

            failing.flush(1L);   // must not throw

            assertThat(received).as("each neighbor's good ghost arrives; the two bad ones are lost alone")
                                .containsExactlyInAnyOrder("Entity[Entity[ok-" + bubble2.id() + "]]", "Entity[Entity[ok-" + other + "]]");
            var warns = warnings.events.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).as("the first such ghost is logged; the second is rate-limited").hasSize(1);
            assertThat(warns.get(0).getFormattedMessage()).contains("cannot be converted").contains("IllegalStateException")
                                                          .doesNotContain("\n");
            assertThat(warns.get(0).getFormattedMessage().length()).isLessThan(600);
        } finally {
            failing.close();
        }
    }

    @Test
    void aSendFailureThatIsNotTheWiresRefusalIsWarnedWithItsCause() {
        var failing = new WireTransport(t1.id) {
            @Override
            public void sendToNeighbor(UUID neighborId, Message message) {
                throw new TransportException("Failed to send to " + neighborId,
                                             new IOException("Not connected to process: p2"));
            }
        };
        var bubble = new Bubble(failing.id, (byte) 10, 10, failing);
        bubble.addNeighbor(bubble2.id());
        var channel = new P2PGhostChannel<StringEntityID, Object>(bubble, StringEntityID::new, STRING_CODEC);
        try {
            channel.sendBatch(bubble2.id(), List.of(ghost("a", null), ghost("b", null)));
            var warns = warnings.events.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(1);
            assertThat(warns.get(0).getFormattedMessage()).contains("Failed to send 2 ghosts to " + bubble2.id())
                                                          .contains("IOException: Not connected to process: p2");
        } finally {
            channel.close();
            bubble.close();
        }
    }
}
