/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How {@link StateMail} puts many messages in one call. That they arrive is part of {@link OwnershipNodesTest}.
 *
 * @author hal.hildebrand
 */
class StateMailTest {

    private static final List<ByteString> MESSAGES = List.of(ByteString.copyFromUtf8("one"), ByteString.EMPTY,
                                                             ByteString.copyFromUtf8("three"));

    private static List<ByteString> opened(byte[] enclosed) {
        return StateMail.open(enclosed).stream().map(ByteString::copyFrom).toList();
    }

    @Test
    void whatIsEnclosedComesOutInOrder() {
        assertEquals(MESSAGES, opened(StateMail.enclose(MESSAGES)));
        assertEquals(List.of(), opened(StateMail.enclose(List.of())));
    }

    /** Another member may send anything: what is whole is read, and nothing is thrown. */
    @Test
    void aCallThatEndsTooSoonOrNamesNoLengthGivesWhatIsWhole() {
        var enclosed = StateMail.enclose(MESSAGES);
        assertEquals(MESSAGES.subList(0, 2), opened(Arrays.copyOf(enclosed, enclosed.length - 1)));
        assertEquals(List.of(), opened(new byte[] { 1, 2 }));
        assertEquals(List.of(), opened(new byte[] { -1, -1, -1, -1, 0 }));
        assertEquals(List.of(), opened(new byte[] { 127, -1, -1, -1, 0 }));
    }

    /** A receiver that throws on one message is told of the ones after it. */
    @Test
    void aReceiverThatThrowsIsToldOfTheMessagesAfter() {
        var told = new ArrayList<ByteString>();
        StateMail.hand((from, message) -> {
            told.add(ByteString.copyFrom(message));
            if (told.size() == 1) {
                throw new IllegalArgumentException("not a message that can be read");
            }
        }, DigestAlgorithm.DEFAULT.getOrigin(), StateMail.enclose(MESSAGES));
        assertEquals(MESSAGES, told);
    }
}
