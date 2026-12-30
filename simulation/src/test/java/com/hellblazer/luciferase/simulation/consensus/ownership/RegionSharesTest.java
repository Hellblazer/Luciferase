/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which regions a node gets that is to have as many as the others. */
class RegionSharesTest {

    private static final Digest      D   = digest("D");
    private static final Set<Digest> ALL = Set.of(A, B, C, D);

    private final OwnershipMaps maps = new OwnershipMaps();
    private long height;

    /** The regions 1 to n, in the order of the curve: {@code hosts} gives each its node. */
    private void open(Digest... hosts) {
        var seed = IntStream.range(0, hosts.length)
                            .mapToObj(i -> new PlacementEntry(new UUID(0, i + 1), TetreeKey.create((byte) 2, i, 0),
                                                              hosts[i]))
                            .toList();
        for (var node : List.of(A, B, C, D)) {
            apply(new Batch(Batch.FORMAT, new BatchId(node, 1, 0), false, node.equals(A) ? seed : List.of(), null, 0,
                            List.of(), List.of(), 0));
        }
    }

    private void apply(Batch batch) {
        maps.apply(batch, ++height);
    }

    private List<Long> stretchFor(Digest node, Set<Digest> members) {
        return RegionShares.stretchFor(node, maps, members).stream().map(e -> e.bubble().getLeastSignificantBits()).toList();
    }

    @Test
    void aNodeGetsBackTheStretchThatTheOthersSharedAfterItsDeath() {
        open(A, A, A, A, B, B, C, C, C, C, C, B);
        assertEquals(List.of(6L, 7L, 8L), stretchFor(D, ALL).stream().sorted().toList(), "B and C had shared 5 to 8");
    }

    @Test
    void itTakesFromThoseThatHaveTheMost() {
        open(A, A, B, B, B, B, B, B);
        assertEquals(List.of(3L, 4L), stretchFor(C, ALL));
        assertEquals(List.of(), stretchFor(B, ALL), "it has more than its share");
        assertEquals(List.of(), stretchFor(A, ALL), "it has its share");
    }

    @Test
    void aNodeThatIsNotThereGetsNothingAndNothingIsTakenFromOne() {
        open(A, A, B, B, B, B, B, B);
        assertEquals(List.of(), stretchFor(C, Set.of(A, B, D)));
        assertEquals(List.of(1L, 2L), stretchFor(C, Set.of(A, C, D)));
    }

    @Test
    void aRegionThatWaitsForItsStateStays() {
        open(B, B, B, B, A, A, A, A);
        apply(new Batch(Batch.FORMAT, new BatchId(A, 1, 1), false, List.of(), null, 0, List.of(), List.of(), List.of(),
                        List.of(), List.of(),
                        new RegionItems(null, List.of(), new RegionMove(B, List.of(new RegionMove.Given(new UUID(0, 5), 1)),
                                                                        List.of()), List.of()), 0));
        assertEquals(B, maps.placement().get(new UUID(0, 5)).orElseThrow().node());
        assertEquals(List.of(1L, 2L), stretchFor(C, Set.of(B, C, D)).stream().limit(2).toList());
        assertEquals(List.of(1L, 2L, 3L, 4L), RegionShares.stretchFor(C, maps, Set.of(B, C)).stream()
                                                          .map(e -> e.bubble().getLeastSignificantBits()).toList());
    }
}
