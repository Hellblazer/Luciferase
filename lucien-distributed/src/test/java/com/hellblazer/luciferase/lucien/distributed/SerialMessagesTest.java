/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SerialMessages}: one message of a stream in flight at a time, in order, and gRPC flow control taken over when
 * the response observer allows it (Luciferase-06ujn).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class SerialMessagesTest {

    @Test
    void aFloodOnAPlainObserverRunsOneHandlerAtATimeAndInOrder() throws Exception {
        int total = 2_000;
        var running = new AtomicInteger();
        var highWater = new AtomicInteger();
        var seen = Collections.synchronizedList(new ArrayList<Integer>());
        var done = new CountDownLatch(total);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var messages = new SerialMessages<Integer>(new PlainObserver(), executor, n -> {
                int now = running.incrementAndGet();
                highWater.accumulateAndGet(now, Math::max);
                Thread.yield();
                seen.add(n);
                running.decrementAndGet();
                done.countDown();
            });
            for (int i = 0; i < total; i++) {
                messages.offer(i);
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "every message is handled");
        }
        assertEquals(1, highWater.get(), "never two handlers of one stream at once");
        var expected = new ArrayList<Integer>();
        for (int i = 0; i < total; i++) {
            expected.add(i);
        }
        assertEquals(expected, seen, "in the order they arrived");
    }

    @Test
    void aFlowControlledObserverHasOneMessageRequestedAtATime() throws Exception {
        var observer = new FlowObserver();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var messages = new SerialMessages<Integer>(observer, executor, n -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertEquals(1, observer.autoRequestDisabled.get(), "auto-request is turned off");
            assertEquals(1, observer.requested.get(), "one message is asked for at the start");

            messages.offer(1);
            assertTrue(started.await(30, TimeUnit.SECONDS));
            assertEquals(1, observer.requested.get(), "the next one is not asked for while the handler runs");

            release.countDown();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (observer.requested.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(2, observer.requested.get(), "and is asked for once the handler is done");
        }
    }

    @Test
    void aHandlerThatThrowsEndsTheStreamReleasesTheSessionAndDropsTheQueue() throws Exception {
        var observer = new FlowObserver();
        var released = new AtomicInteger();
        var handled = Collections.synchronizedList(new ArrayList<Integer>());
        var firstRunning = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var messages = new SerialMessages<Integer>(observer, executor, n -> {
                handled.add(n);
                if (n == 0) {
                    firstRunning.countDown();
                    try {
                        proceed.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("the first message is bad");
                }
            }, () -> {
                released.incrementAndGet();
                return true;
            });
            messages.offer(0);
            assertTrue(firstRunning.await(30, TimeUnit.SECONDS));
            messages.offer(1);   // queued behind the first
            messages.offer(2);
            proceed.countDown();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (observer.errors.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            messages.offer(3);   // after the failure; closing the executor below waits for any task it started
        }
        assertEquals(1, observer.errors.size(), "the client is told once");
        assertEquals(io.grpc.Status.Code.INTERNAL,
                     ((io.grpc.StatusRuntimeException) observer.errors.get(0)).getStatus().getCode());
        assertEquals(1, released.get(), "the session is released once, before the client is told");
        assertEquals(List.of(0), handled, "the queued messages are dropped and later ones are ignored");
    }

    @Test
    void aStreamThatSomeoneElseAlreadyEndedIsNotTold() throws Exception {
        var observer = new FlowObserver();
        var done = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var messages = new SerialMessages<Integer>(observer, executor, n -> {
                try {
                    throw new IllegalStateException("bad");
                } finally {
                    done.countDown();
                }
            }, () -> false);
            messages.offer(0);
            assertTrue(done.await(30, TimeUnit.SECONDS));
        }
        assertTrue(observer.errors.isEmpty(), "release said the stream was not ours to end");
    }

    private static class PlainObserver implements StreamObserver<Object> {
        @Override public void onNext(Object value) { }
        @Override public void onError(Throwable t) { }
        @Override public void onCompleted() { }
    }

    private static final class FlowObserver extends ServerCallStreamObserver<Object> {
        final AtomicInteger autoRequestDisabled = new AtomicInteger();
        final AtomicInteger requested           = new AtomicInteger();
        final List<Throwable> errors            = Collections.synchronizedList(new ArrayList<>());

        @Override public boolean isReady() { return true; }
        @Override public void setOnReadyHandler(Runnable onReadyHandler) { }
        @Override public void request(int count) { requested.addAndGet(count); }
        @Override public void setMessageCompression(boolean enable) { }
        @Override public void disableAutoInboundFlowControl() { autoRequestDisabled.incrementAndGet(); }
        @Override public void disableAutoRequest() { autoRequestDisabled.incrementAndGet(); }
        @Override public boolean isCancelled() { return false; }
        @Override public void setOnCancelHandler(Runnable onCancelHandler) { }
        @Override public void setCompression(String compression) { }
        @Override public void onNext(Object value) { }
        @Override public void onError(Throwable t) { errors.add(t); }
        @Override public void onCompleted() { }
    }
}
