/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.RoutableService;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import io.grpc.CallOptions;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.ServerServiceDefinition;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static io.grpc.MethodDescriptor.generateFullMethodName;

/**
 * Brings the state messages of an {@link OwnershipNode} to nodes in other processes, over the connections that Delos has
 * between them already. The receiver takes the sender from the certificate of the connection and not from the message.
 * <p>
 * A message that does not arrive is not sent again here: the node does that for as long as the log waits for the state.
 * <p>
 * There is one call at a time to a member, with all that waits for it by then, each message once. A node that starts
 * again is sent hundreds of states over and over until it has caught up with the log, and a call for each took more of
 * its processor than its log did.
 *
 * @author hal.hildebrand
 */
final class StateMail {

    private static final Logger   log    = LoggerFactory.getLogger(StateMail.class);
    private static final String   NAME   = "luciferase.simulation.OwnershipStates";
    /** After this the node will have sent the state again more than once. */
    private static final Duration WITHIN = Duration.ofSeconds(2);

    /** The most messages in one call: far below what gRPC takes. */
    private static final int                              AT_ONCE  = 1000;
    private static final byte[]                           RECEIVED = new byte[0];
    private static final MethodDescriptor<byte[], byte[]> SEND     = MethodDescriptor.newBuilder(new Bytes(), new Bytes())
                                                                                     .setType(MethodType.UNARY)
                                                                                     .setFullMethodName(
                                                                                     generateFullMethodName(NAME, "Send"))
                                                                                     .build();

    /** The bytes are the message, as the node has encoded them. */
    private static final class Bytes implements MethodDescriptor.Marshaller<byte[]> {

        @Override
        public InputStream stream(byte[] message) {
            return new ByteArrayInputStream(message);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** One use of the connection to a member. */
    private record Letter(ManagedServerChannel channel, Member member) implements Link {

        private void send(byte[] message) {
            ClientCalls.blockingUnaryCall(channel, SEND,
                                          CallOptions.DEFAULT.withDeadlineAfter(WITHIN.toNanos(), TimeUnit.NANOSECONDS)
                                                             .withCallCredentials(channel.getCredentials()), message);
        }

        @Override
        public Member getMember() {
            return member;
        }

        @Override
        public void close() {
            if (channel != null) {
                channel.release();
            }
        }
    }

    private final Digest                                                   self;
    private final CommonCommunications<Letter, BiConsumer<Digest, byte[]>> connections;
    /** What waits for each member that a call is going to. A member has an entry for as long as one of its calls does. */
    private final Map<Digest, Set<ByteString>>                             waiting = new ConcurrentHashMap<>();

    /**
     * @param group    the group's identifier, the same on all its nodes
     * @param receiver told of each message that comes, with its sender
     */
    StateMail(Router router, Member self, Digest group, BiConsumer<Digest, byte[]> receiver) {
        this.self = self.getId();
        this.connections = router.create(self, group, receiver, NAME, routing -> service(router, routing),
                                         channel -> new Letter(channel, channel.getMember()), new Letter(null, self));
    }

    private static ServerServiceDefinition definition(Router router,
                                                      RoutableService<BiConsumer<Digest, byte[]>> routing) {
        return ServerServiceDefinition.builder(NAME).addMethod(SEND, ServerCalls.asyncUnaryCall((message, answer) -> {
            var from = router.getClientIdentityProvider().getFrom();
            routing.evaluate(answer, receiver -> {
                open(message).forEach(each -> receiver.accept(from, each));
                answer.onNext(RECEIVED);
                answer.onCompleted();
            });
        })).build();
    }

    private static io.grpc.BindableService service(Router router,
                                                   RoutableService<BiConsumer<Digest, byte[]>> routing) {
        return () -> definition(router, routing);
    }

    /** The messages in one array of bytes, each after its length. */
    static byte[] enclose(List<ByteString> messages) {
        var all = ByteBuffer.allocate(messages.stream().mapToInt(m -> Integer.BYTES + m.size()).sum());
        messages.forEach(m -> {
            all.putInt(m.size());
            m.copyTo(all);
        });
        return all.array();
    }

    /** What {@link #enclose} made one of. Of bytes that it did not make, those that can be read as messages. */
    static List<byte[]> open(byte[] enclosed) {
        var all = ByteBuffer.wrap(enclosed);
        var messages = new ArrayList<byte[]>();
        while (all.remaining() >= Integer.BYTES) {
            var size = all.getInt();
            if (size < 0 || size > all.remaining()) {
                log.warn("Dropped the rest of a call of {} bytes: no message of {} is in it", enclosed.length, size);
                break;
            }
            var message = new byte[size];
            all.get(message);
            messages.add(message);
        }
        return messages;
    }

    /** Send the message, once, and do not wait for it. */
    void send(Member target, byte[] message) {
        var starts = new boolean[1];
        waiting.compute(target.getId(), (id, messages) -> {
            starts[0] = messages == null;
            var all = messages == null ? new LinkedHashSet<ByteString>() : messages;
            all.add(ByteString.copyFrom(message));
            return all;
        });
        if (starts[0]) {
            Thread.ofVirtual().start(() -> deliver(target));
        }
    }

    private void deliver(Member target) {
        for (var next = take(target.getId()); !next.isEmpty(); next = take(target.getId())) {
            try (var letter = connections.connect(target)) {
                if (letter != null) {
                    letter.send(enclose(next));
                }
            } catch (StatusRuntimeException e) {
                log.debug("{} states did not get from: {} to: {}: {}", next.size(), self, target.getId(),
                          e.getStatus());
            } catch (RuntimeException e) {
                log.warn("{} states did not get from: {} to: {}", next.size(), self, target.getId(), e);
            }
        }
    }

    /** The next messages for the member. If there are none, it has no entry any more, and the next message starts a call. */
    private List<ByteString> take(Digest target) {
        var next = new ArrayList<ByteString>();
        waiting.computeIfPresent(target, (id, messages) -> {
            for (var each = messages.iterator(); each.hasNext() && next.size() < AT_ONCE; ) {
                next.add(each.next());
                each.remove();
            }
            return next.isEmpty() ? null : messages;
        });
        return next;
    }
}
