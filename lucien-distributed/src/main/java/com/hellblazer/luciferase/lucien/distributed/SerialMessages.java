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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Runs the messages of one inbound stream one at a time, in the order they arrived (Luciferase-06ujn).
 *
 * <p>A handler that submits a task per message lets a client that floods one stream put as many tasks in flight as it
 * has messages, and the tasks may run in any order. This class keeps one task per stream in flight. When the response
 * observer is a {@link ServerCallStreamObserver} (it always is on a gRPC server) it also takes over flow control:
 * auto-request is turned off, one message is requested at the start and one more after each message has been handled,
 * so a client that sends faster than the handler runs is held back by gRPC's own flow control and nothing queues here.
 * With any other observer (a test calling the service directly) the messages queue, still one at a time and in order.
 *
 * @param <T> the message type
 * @author hal.hildebrand
 */
public final class SerialMessages<T> {

    private static final Logger log = LoggerFactory.getLogger(SerialMessages.class);

    private final Queue<T>                    queue   = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean               running = new AtomicBoolean();
    private final Executor                    executor;
    private final Consumer<T>                 handler;
    private final ServerCallStreamObserver<?> flow;

    /**
     * Must be created inside the service method that returns the request observer, before it returns, because it turns
     * auto-request off.
     *
     * @param responseObserver the stream's response observer
     * @param executor         runs the handler
     * @param handler          handles one message; an exception it throws is logged and the stream goes on
     */
    public SerialMessages(StreamObserver<?> responseObserver, Executor executor, Consumer<T> handler) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.handler = Objects.requireNonNull(handler, "handler");
        if (Objects.requireNonNull(responseObserver, "responseObserver") instanceof ServerCallStreamObserver<?> call) {
            call.disableAutoRequest();
            call.request(1);
            this.flow = call;
        } else {
            this.flow = null;
        }
    }

    /** Takes a message from the stream. */
    public void offer(T message) {
        queue.add(message);
        drain();
    }

    private void drain() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            try {
                T message;
                while ((message = queue.poll()) != null) {
                    try {
                        handler.accept(message);
                    } catch (RuntimeException e) {
                        log.error("Error handling a stream message: {}", e.getMessage(), e);
                    } finally {
                        requestNext();
                    }
                }
            } finally {
                running.set(false);
                if (!queue.isEmpty()) {
                    drain();
                }
            }
        });
    }

    private void requestNext() {
        if (flow == null) {
            return;
        }
        try {
            flow.request(1);
        } catch (RuntimeException e) {
            // the call has ended; there is nothing left to request
        }
    }
}
