// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.lifecycle;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.consensus.committee.CommitteeBallotBox;
import com.hellblazer.luciferase.simulation.consensus.committee.CommitteeConfig;
import com.hellblazer.luciferase.simulation.consensus.committee.CommitteeVotingProtocol;
import com.hellblazer.luciferase.simulation.consensus.committee.MigrationProposal;
import com.hellblazer.luciferase.simulation.distributed.network.GrpcBubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.ghost.InMemoryGhostChannel;
import com.hellblazer.luciferase.simulation.viz.render.AdaptiveRegionManager;
import com.hellblazer.luciferase.simulation.viz.render.EntityStreamConsumer;
import com.hellblazer.luciferase.simulation.viz.render.PerformanceConfig;
import com.hellblazer.luciferase.simulation.viz.render.UpstreamConfig;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Message;
import com.hellblazer.luciferase.simulation.von.MessageFactory;
import com.hellblazer.luciferase.simulation.von.Transport;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A task scheduled to run once has its failure logged: the future an executor keeps it in is read by nobody. Each case
 * makes the owner schedule its task, and runs that task.
 */
class OneShotTaskFailureTest {

    private static final class InjectedError extends Error {
        private InjectedError() {
            super("injected");
        }
    }

    /** The one-shot tasks the owner under test has scheduled, in order. */
    private final List<Runnable> scheduled = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler = recordingScheduler();
    private final List<Runnable> detach = new ArrayList<>();

    private ScheduledExecutorService recordingScheduler() {
        var recording = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            scheduled.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(recording).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        return recording;
    }

    /** Put the recording scheduler where the owner keeps its own, which is shut down. */
    private void recordSchedulesOf(Object owner, String schedulerField) throws Exception {
        var field = owner.getClass().getDeclaredField(schedulerField);
        field.setAccessible(true);
        ((ScheduledExecutorService) field.get(owner)).shutdownNow();
        field.set(owner, scheduler);
    }

    private List<ILoggingEvent> errorsOf(Class<?> owner) {
        var logger = (Logger) LoggerFactory.getLogger(owner);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        detach.add(() -> logger.detachAppender(appender));
        return appender.list;
    }

    @AfterEach
    void detachAppenders() {
        detach.forEach(Runnable::run);
    }

    private static List<ILoggingEvent> thrownErrors(List<ILoggingEvent> log) {
        return log.stream()
                  .filter(e -> e.getLevel() == Level.ERROR && e.getThrowableProxy() != null
                               && e.getThrowableProxy().getClassName().equals(InjectedError.class.getName()))
                  .toList();
    }

    private void assertLoggedAndThrown(List<ILoggingEvent> log, Runnable task) {
        assertThrows(InjectedError.class, task::run);
        assertEquals(1, thrownErrors(log).size(), log.toString());
    }

    private static void set(Object owner, String name, Object value) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner, value);
    }

    @Test
    void aVotingTimeoutThatThrowsIsLogged() throws Exception {
        var log = errorsOf(CommitteeVotingProtocol.class);
        @SuppressWarnings("unchecked")
        DynamicContext<Member> context = mock(DynamicContext.class);
        var view = DigestAlgorithm.DEFAULT.getOrigin();
        var protocol = new CommitteeVotingProtocol(context, CommitteeConfig.defaultConfig(), scheduler);
        var ballots = mock(CommitteeBallotBox.class);
        set(protocol, "ballotBox", ballots);
        doReturn(new CompletableFuture<Boolean>()).when(ballots).getResult(any());
        var result = protocol.requestConsensus(new MigrationProposal(UUID.randomUUID(), UUID.randomUUID(), view, view,
                                                                     view, 1L), Set.of(view));
        doAnswer(invocation -> {
            throw new InjectedError();
        }).when(ballots).getResultIfPresent(any());

        assertLoggedAndThrown(log, scheduled.get(0));
        assertTrue(result.isCompletedExceptionally(), "nothing else will ever complete it");
        assertEquals(InjectedError.class, result.handle((approved, failure) -> failure.getClass()).join());
    }

    private record Joining(Bubble bubble, Consumer<Message> handler, AtomicInteger responses,
                           Message.JoinRequest request) {
    }

    /** A bubble whose join responses fail: each send takes the next of {@code failures}, then they succeed. */
    private Joining joining(Throwable... failures) throws Exception {
        var responses = new AtomicInteger();
        var transport = mock(Transport.class);
        doAnswer(invocation -> {
            if (invocation.getArgument(1) instanceof Message.JoinResponse) {
                var send = responses.getAndIncrement();
                if (send < failures.length) {
                    throw failures[send];
                }
            }
            return null;
        }).when(transport).sendToNeighbor(any(), any());
        var bubble = new Bubble(UUID.randomUUID(), (byte) 10, 16L, transport);
        recordSchedulesOf(bubble, "retryScheduler");
        bubble.addEntity("entity", new Point3f(0.5f, 0.5f, 0.5f), "content");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Message>> handler = ArgumentCaptor.forClass(Consumer.class);
        org.mockito.Mockito.verify(transport).onMessage(handler.capture());
        var request = MessageFactory.system()
                                    .createJoinRequest(UUID.randomUUID(), new Point3d(0.6, 0.6, 0.6), bubble.bounds());
        return new Joining(bubble, handler.getValue(), responses, request);
    }

    @Test
    void aJoinResponseRetryThatFailsUncheckedIsRetriedAgain() throws Exception {
        var joining = joining(new Transport.TransportException("unreachable"), new IllegalStateException("injected"));
        joining.handler().accept(joining.request());

        scheduled.get(0).run();
        assertEquals(2, scheduled.size(), "another attempt is scheduled");
        scheduled.get(1).run();

        assertEquals(3, joining.responses().get());
        assertTrue(joining.bubble().neighbors().contains(joining.request().joinerId()));
    }

    @Test
    void aJoinResponseThatFailsSaysWhatWasThrownAtEveryAttempt() throws Exception {
        var log = errorsOf(Bubble.class);
        var failures = new RuntimeException[5];
        java.util.Arrays.setAll(failures, i -> new IllegalStateException("injected " + i));
        var joining = joining(failures);
        joining.handler().accept(joining.request());

        for (var retry = 0; retry < 4; retry++) {
            scheduled.get(retry).run();
        }

        var lines = log.stream()
                       .filter(e -> e.getFormattedMessage().startsWith("Failed to send JOIN response"))
                       .toList();
        assertEquals(5, lines.size(), log.toString());
        assertEquals(Level.ERROR, lines.get(4).getLevel());
        lines.forEach(line -> assertNotNull(line.getThrowableProxy(), line.getFormattedMessage()));
    }

    @Test
    void anErrorInAJoinResponseRetryIsLogged() throws Exception {
        var log = errorsOf(Bubble.class);
        var joining = joining(new Transport.TransportException("unreachable"), new InjectedError());
        joining.handler().accept(joining.request());

        assertLoggedAndThrown(log, scheduled.get(0));
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void anErrorInAGrpcSendRetryIsLogged() throws Exception {
        var log = errorsOf(GrpcBubbleNetworkChannel.class);
        var channel = new GrpcBubbleNetworkChannel(true);
        recordSchedulesOf(channel, "retryScheduler");
        var attempts = new AtomicInteger();
        Consumer<StreamObserver> rpc = observer -> {
            if (attempts.incrementAndGet() == 1) {
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
            } else {
                throw new InjectedError();
            }
        };
        var send = GrpcBubbleNetworkChannel.class.getDeclaredMethod("sendWithRetry", String.class, UUID.class,
                                                                    int.class, Consumer.class, Consumer.class,
                                                                    Runnable.class);
        send.setAccessible(true);
        var gaveUp = new AtomicInteger();
        send.invoke(channel, "test", UUID.randomUUID(), 0, rpc, (Consumer<Object>) r -> { },
                    (Runnable) gaveUp::incrementAndGet);

        assertLoggedAndThrown(log, scheduled.get(0));
        assertEquals(1, gaveUp.get(), "the caller is told the send is over");
    }

    @Test
    void anErrorInADelayedGhostDeliveryIsLogged() throws Exception {
        var log = errorsOf(InMemoryGhostChannel.class);
        var constructor = InMemoryGhostChannel.class.getDeclaredConstructor(long.class, ScheduledExecutorService.class);
        constructor.setAccessible(true);
        InMemoryGhostChannel<?, ?> channel = constructor.newInstance(5L, scheduler);
        channel.onReceive((target, ghosts) -> {
            throw new InjectedError();
        });
        channel.sendBatch(UUID.randomUUID(), List.of());

        assertLoggedAndThrown(log, scheduled.get(0));
    }

    private EntityStreamConsumer consumer() {
        var consumer = new EntityStreamConsumer(List.of(), mock(AdaptiveRegionManager.class),
                                                PerformanceConfig.testing(), Clock.system(), scheduler);
        consumer.start();
        return consumer;
    }

    private static void invoke(EntityStreamConsumer consumer, String name, java.net.URI upstream) throws Exception {
        var method = EntityStreamConsumer.class.getDeclaredMethod(name, java.net.URI.class);
        method.setAccessible(true);
        method.invoke(consumer, upstream);
    }

    /** Wait for the {@code count}th scheduled task: a connection fails on another thread. */
    private Runnable awaitScheduled(int count) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (scheduled.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertTrue(scheduled.size() >= count, () -> "scheduled " + scheduled.size() + " of " + count + " tasks");
        return scheduled.get(count - 1);
    }

    @Test
    void anErrorInACircuitBreakerCheckIsLogged() throws Exception {
        var log = errorsOf(EntityStreamConsumer.class);
        // No port 99999: every connection fails
        var upstream = new UpstreamConfig(java.net.URI.create("ws://localhost:99999/ws/entities"), "unreachable");
        var clock = mock(Clock.class);
        var consumer = new EntityStreamConsumer(List.of(upstream), mock(AdaptiveRegionManager.class),
                                                PerformanceConfig.testing(), clock, scheduler);
        try {
            consumer.start();
            for (var reconnect = 1; reconnect <= 10; reconnect++) {
                awaitScheduled(reconnect).run();
            }
            var check = awaitScheduled(11); // the eleventh failure opens the breaker
            assertTrue(consumer.getUpstreamHealth(upstream.uri()).circuitBreakerOpen(), "the breaker is open");
            doAnswer(invocation -> {
                throw new InjectedError();
            }).when(clock).currentTimeMillis();

            assertLoggedAndThrown(log, check);
        } finally {
            consumer.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void anErrorInADeferredReconnectIsLogged() throws Exception {
        var log = errorsOf(EntityStreamConsumer.class);
        var consumer = consumer();
        try {
            // The state reconnectWithBackoff needs: one upstream it has already connected to
            var upstream = java.net.URI.create("ws://localhost:1/ws/entities");
            var stateType = Class.forName(EntityStreamConsumer.class.getName() + "$UpstreamState");
            var constructor = stateType.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            var state = constructor.newInstance(upstream, "test", null, new java.util.concurrent.atomic.AtomicBoolean(),
                                                new AtomicInteger(), new java.util.concurrent.atomic.AtomicLong(),
                                                new java.util.concurrent.atomic.AtomicBoolean(),
                                                new java.util.concurrent.atomic.AtomicBoolean());
            var connections = new java.util.concurrent.ConcurrentHashMap<java.net.URI, Object>();
            connections.put(upstream, state);
            set(consumer, "connections", connections);
            var upstreams = mock(List.class);
            doAnswer(invocation -> {
                throw new InjectedError();
            }).when(upstreams).stream();
            set(consumer, "upstreams", upstreams);
            invoke(consumer, "reconnectWithBackoff", upstream);

            scheduled.get(0).run();      // hands the reconnect to another thread

            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (thrownErrors(log).isEmpty()) {
                assertTrue(System.nanoTime() < deadline, "the reconnect's failure is logged: " + log);
                Thread.onSpinWait();
            }
        } finally {
            consumer.close();
        }
    }

    @Test
    void aReconnectThatCannotBeHandedOverIsLogged() throws Exception {
        var log = errorsOf(EntityStreamConsumer.class);
        var consumer = consumer();
        try {
            var upstream = java.net.URI.create("ws://localhost:1/ws/entities");
            var stateType = Class.forName(EntityStreamConsumer.class.getName() + "$UpstreamState");
            var constructor = stateType.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            var state = constructor.newInstance(upstream, "test", null, new java.util.concurrent.atomic.AtomicBoolean(),
                                                new AtomicInteger(), new java.util.concurrent.atomic.AtomicLong(),
                                                new java.util.concurrent.atomic.AtomicBoolean(),
                                                new java.util.concurrent.atomic.AtomicBoolean());
            var connections = new java.util.concurrent.ConcurrentHashMap<java.net.URI, Object>();
            connections.put(upstream, state);
            set(consumer, "connections", connections);
            var poolField = EntityStreamConsumer.class.getDeclaredField("virtualThreadPool");
            poolField.setAccessible(true);
            ((java.util.concurrent.ExecutorService) poolField.get(consumer)).shutdownNow();
            invoke(consumer, "reconnectWithBackoff", upstream);

            assertThrows(java.util.concurrent.RejectedExecutionException.class, scheduled.get(0)::run);

            var errors = log.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), log.toString());
            assertEquals("Reconnect to " + upstream + " failed", errors.get(0).getFormattedMessage());
        } finally {
            consumer.close();
        }
    }
}
