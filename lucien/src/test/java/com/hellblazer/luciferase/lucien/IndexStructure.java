// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything an index holds, node by node: empty nodes too, the ids as a sorted list so that a double listing shows,
 * the spanning marks, and whether the node is split. {@code nodes()} leaves out empty nodes, so it cannot tell two
 * indexes apart by their split nodes.
 */
final class IndexStructure {

    record Node(List<LongEntityID> ids, List<LongEntityID> spanning, boolean split) {}

    private IndexStructure() {
    }

    static Map<SpatialKey<?>, Node> of(AbstractSpatialIndex<?, LongEntityID, String> index) {
        var structure = new HashMap<SpatialKey<?>, Node>();
        index.getSpatialIndex().forEach((key, node) -> {
            var ids = node.getEntityIds().stream().sorted().toList();
            structure.put((SpatialKey<?>) key,
                          new Node(ids, ids.stream().filter(node::isSpanning).toList(), node.hasChildren()));
        });
        return structure;
    }
}
