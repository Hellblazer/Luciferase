/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * One change of region of one entity of a direct world (RDR-027, "Direct handover"). An entity is born with number 0,
 * and each departure adds one.
 */
public record Crossing(String entityId, long number) implements Comparable<Crossing> {

    public Crossing {
        EntityIds.require(entityId);
        if (number < 1) {
            throw new IllegalArgumentException("a departure has a number from 1 on: " + number);
        }
    }

    @Override
    public int compareTo(Crossing other) {
        var byEntity = entityId.compareTo(other.entityId);
        return byEntity != 0 ? byEntity : Long.compare(number, other.number);
    }
}
