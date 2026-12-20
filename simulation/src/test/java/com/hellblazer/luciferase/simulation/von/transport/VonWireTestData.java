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

package com.hellblazer.luciferase.simulation.von.transport;

import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.simulation.distributed.migration.EntitySnapshot;
import com.hellblazer.luciferase.simulation.distributed.migration.IdempotencyToken;
import com.hellblazer.luciferase.simulation.von.Message;
import com.hellblazer.luciferase.simulation.von.MigrationProtocolMessages;
import com.hellblazer.luciferase.simulation.von.TransportBubbleBounds;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportNeighborInfo;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Fixed, distinguishable sample data for the VoN wire tests. Every value is different from every other
 * and from the type's default, so a field that is dropped, swapped or defaulted shows up in an equality
 * check.
 */
final class VonWireTestData {

    static final UUID A = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    static final UUID B = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    static final UUID C = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
    static final UUID D = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd");
    static final UUID E = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee");

    private VonWireTestData() {
    }

    static BubbleBounds bounds1() {
        return BubbleBounds.fromEntityPositions(List.of(new Point3f(10, 20, 30), new Point3f(60, 70, 80),
                                                        new Point3f(15, 5, 95)));
    }

    static BubbleBounds bounds2() {
        return BubbleBounds.fromEntityPositions(List.of(new Point3f(110, 120, 130), new Point3f(160, 170, 180)));
    }

    static TransportGhostData ghost(int n) {
        return new TransportGhostData("ghost-" + n, 1.5f + n, 2.5f + n, 3.5f + n, "java.lang.String", "value-" + n,
                                      "tree-" + n, 11L + n, 12L + n, 13L + n, 0.25f + n, -0.5f - n, 0.75f + n);
    }

    /** Every one of the 14 components of the record set to a distinct, non-default value. */
    static TransportVonMessage fullyPopulated() {
        var neighborWithBounds = new TransportNeighborInfo(C.toString(), 7.125, 8.25, 9.5,
                                                           TransportBubbleBounds.from(bounds1()));
        var neighborWithoutBounds = new TransportNeighborInfo(D.toString(), -1.0000000000000002, 2.5, 3.5);
        return new TransportVonMessage(
            "Migration", A.toString(), B.toString(),
            1.0000000000000002, -2.5, 3.1415926535897932,
            "entity-\u03c0", 1234567890123L,
            new ArrayList<>(List.of(ghost(1), ghost(2))), 77L,
            new ArrayList<>(List.of(neighborWithBounds, neighborWithoutBounds)),
            E.toString(), TransportBubbleBounds.from(bounds2()), fullMigration());
    }

    static TransportMigrationMessage fullMigration() {
        return new TransportMigrationMessage(
            "PrepareRequest", A.toString(), 5555L,
            "tok-entity", B.toString(), C.toString(), 6666L, D.toString(),
            "snap-entity", 1.5, -2.5, 3.5, "snap-content", E.toString(), 7777L, 8888L, 9999L,
            C.toString(), D.toString(),
            Boolean.TRUE, "because", B.toString(), Boolean.TRUE);
    }

    static List<Message> everyMessageKind() {
        var ghost = new Message.TransportGhost("e1", new Point3f(1, 2, 3), "java.lang.String", "v", "tree-1", 1L, 2L, 3L,
                                               new Vector3f(0.5f, -0.5f, 0.25f));
        var neighbor = new Message.NeighborInfo(UUID.randomUUID(), new Point3d(1, 2, 3), bounds1());
        var token = new IdempotencyToken("entity-7", B, C, 4242L, D);
        var snapshot = new EntitySnapshot("entity-7", new Point3d(1.0, 2.0, 3.0), "payload", B, 5L, 9L, 4243L);
        return List.of(
            new Message.JoinRequest(UUID.randomUUID(), new Point3d(1, 2, 3), bounds1(), 1L),
            new Message.JoinResponse(UUID.randomUUID(), Set.of(neighbor), 2L),
            new Message.JoinResponse(UUID.randomUUID(), Set.of(), 2L),
            new Message.Move(UUID.randomUUID(), new Point3d(4, 5, 6), bounds2(), 3L),
            new Message.Leave(UUID.randomUUID(), 4L),
            new Message.GhostSync(UUID.randomUUID(), List.of(ghost), 9L, 5L),
            new Message.GhostSync(UUID.randomUUID(), List.of(), 9L, 5L),
            new Message.Ack(UUID.randomUUID(), UUID.randomUUID(), 6L),
            new Message.Query(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "position", 7L),
            new Message.QueryResponse(UUID.randomUUID(), UUID.randomUUID(), "{}", 8L),
            new MigrationProtocolMessages.PrepareRequest(A, token, snapshot, B, C, 10L),
            new MigrationProtocolMessages.PrepareResponse(A, true, "ok", D, 11L),
            new MigrationProtocolMessages.CommitRequest(A, true, 12L),
            new MigrationProtocolMessages.CommitResponse(A, false, "no", 13L),
            new MigrationProtocolMessages.AbortRequest(A, "view-changed", 14L),
            new MigrationProtocolMessages.AbortResponse(A, true, 15L));
    }
}
