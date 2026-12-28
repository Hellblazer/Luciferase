/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.RoutableService;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import io.grpc.CallOptions;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Brings the state messages of an {@link OwnershipNode} to nodes in other processes, over the connections that Delos has
 * between them already. The receiver takes the sender from the certificate of the connection and not from the message.
 * <p>
 * A message that does not arrive is not sent again here: the node does that for as long as the log waits for the state.
 *
 * @author hal.hildebrand
 */
final class StateMail {

    private static final Logger   log    = LoggerFactory.getLogger(StateMail.class);
    private static final String   NAME   = "luciferase.simulation.OwnershipStates";
    /** After this the node will have sent the state again more than once. */
    private static final Duration WITHIN = Duration.ofSeconds(2);

    private static final MethodDescriptor<BytesValue, Empty> SEND = MethodDescriptor.<BytesValue, Empty>newBuilder()
                                                                                    .setType(
                                                                                    MethodDescriptor.MethodType.UNARY)
                                                                                    .setFullMethodName(
                                                                                    MethodDescriptor.generateFullMethodName(
                                                                                    NAME, "Send"))
                                                                                    .setRequestMarshaller(
                                                                                    ProtoUtils.marshaller(
                                                                                    BytesValue.getDefaultInstance()))
                                                                                    .setResponseMarshaller(
                                                                                    ProtoUtils.marshaller(
                                                                                    Empty.getDefaultInstance()))
                                                                                    .build();

    /** One use of the connection to a member. */
    private record Letter(ManagedServerChannel channel, Member member) implements Link {

        private void send(byte[] message) {
            ClientCalls.blockingUnaryCall(channel, SEND,
                                          CallOptions.DEFAULT.withDeadlineAfter(WITHIN.toNanos(), TimeUnit.NANOSECONDS)
                                                             .withCallCredentials(channel.getCredentials()),
                                          BytesValue.of(ByteString.copyFrom(message)));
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
                receiver.accept(from, message.getValue().toByteArray());
                answer.onNext(Empty.getDefaultInstance());
                answer.onCompleted();
            });
        })).build();
    }

    private static io.grpc.BindableService service(Router router,
                                                   RoutableService<BiConsumer<Digest, byte[]>> routing) {
        return () -> definition(router, routing);
    }

    /** Send the message, once, and do not wait for it. */
    void send(Member target, byte[] message) {
        Thread.ofVirtual().start(() -> {
            try (var letter = connections.connect(target)) {
                if (letter != null) {
                    letter.send(message);
                }
            } catch (StatusRuntimeException e) {
                log.debug("A state did not get from: {} to: {}: {}", self, target.getId(), e.getStatus());
            }
        });
    }
}
