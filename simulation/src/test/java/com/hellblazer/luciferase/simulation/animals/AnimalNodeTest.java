/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Intent;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.consensus.choam.NodeWorld;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What an {@link AnimalNode} tells the ownership node and the other animal nodes. Two of them share a world of 1024: the
 * border is where the first half of the curve ends, at x = 512. The animals go straight on.
 */
class AnimalNodeTest {

    private static final double TICK   = 0.05;
    private static final Digest WEST   = SeveralWorlds.node(0);
    private static final Digest EAST   = SeveralWorlds.node(1);
    private static final String HUNTER = "00000000-0000-0000-0000-000000000002";
    private static final String PREY   = "00000000-0000-0000-0000-000000000009";
    private static final String YOUNG  = "00000000-0000-0000-0000-00000000000a";

    /** Bears a young one at every step. */
    private record Fertile() implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            perception.intend(new Intent.Birth());
            return velocity;
        }

        @Override
        public float getAoiRadius() {
            return 100;
        }

        @Override
        public float getMaxSpeed() {
            return 100;
        }
    }

    /** An ownership node that lets everything run that is not dying, and notes how far each was last asked to go. */
    private final class Node implements NodeWorld.Turn {
        private final Digest              id;
        private final AnimalNode          animals;
        private final Map<String, Double> asked   = new HashMap<>();
        private final List<EntityState>   births  = new ArrayList<>();
        private final Set<String>         dying   = new HashSet<>();
        private       Optional<String>    young   = Optional.empty();
        private       Set<Digest>         members = Set.of(WEST, EAST);
        private final List<String>        watched = new ArrayList<>();
        /** What a camera gets. */
        private       List<String>        shown   = List.of();
        private       int                 sent;
        /** The strikes in the last batch sent. */
        private       int                 strikes;

        private Node(Digest id, EntityBehavior hunters) {
            this.id = id;
            var settings = new AnimalWorld.Settings(1, 1024, Ecology.DEFAULT, (float) TICK, 100, 74, 1, 10);
            animals = new AnimalNode(id, 1, 0, settings,
                                     Map.of(EntityType.PREY, new AnimalWorldTest.Straight(0), EntityType.PREDATOR, hunters),
                                     REGIONS, (to, bytes) -> {
                sent++;
                strikes = NeighbourBatchCodec.decode(bytes).strikes().size();
                (to.equals(WEST) ? west : east).animals.receive(id, bytes);
            }, (tick, world, step) -> {
                watched.add(tick + " " + step.moved().stream().map(AnimalWorld.Moved::id).toList());
                shown = world.shown().stream().map(it -> it.id()).toList();
            });
        }

        private NodeWorld.Step step() {
            asked.clear();
            var step = animals.step(TICK, this);
            step.ran().keySet().forEach(it -> assertEquals(animals.state(it).velocity().length() * TICK, asked.get(it), 1e-6,
                                                           "the node was last asked about another distance: " + it));
            dying.addAll(step.removed());
            return step;
        }

        @Override
        public Set<UUID> regions() {
            return Set.of();
        }

        @Override
        public List<PlacementEntry> placement() {
            return REGIONS.placement(List.of(WEST, EAST));
        }

        @Override
        public Set<Digest> members() {
            return members;
        }

        @Override
        public boolean mayRun(String entityId, double distance) {
            asked.put(entityId, distance);
            return !dying.contains(entityId);
        }

        @Override
        public Optional<String> create(EntityState state, String parent) {
            assertEquals(HUNTER, parent);
            births.add(state);
            return young;
        }
    }

    private static final AnimalRegions REGIONS = new AnimalRegions(1024, 512);

    private Node west = new Node(WEST, new AnimalWorldTest.Straight(100));
    private Node east = new Node(EAST, new AnimalWorldTest.Straight(100));

    private static EntityState hunter(double x) {
        return AnimalWorldTest.animal(EntityType.PREDATOR, x, 20, PREY, 1000);
    }

    private static EntityState prey(double x) {
        return AnimalWorldTest.animal(EntityType.PREY, x, 10, null, BehaviourMemory.UNSET_ENERGY);
    }

    /** The hunter in the west takes the prey in the east. */
    private NodeWorld.Step caught() {
        west.animals.put(HUNTER, hunter(500));
        east.animals.put(PREY, prey(520));
        east.step();
        west.step();
        return east.step();
    }

    @Test
    void aPreyTakenAcrossTheBorderIsRemovedAndKeptUntilTheNodeDropsIt() {
        var step = caught();
        assertEquals(Set.of(PREY), step.removed());
        assertEquals(Map.of(), step.ran());
        assertEquals(prey(520).type(), east.animals.state(PREY).type());
        assertEquals(Set.of(PREY), east.step().removed());
        west.step();
        assertEquals(Ecology.DEFAULT.fed(hunter(500).memory()).energy(), west.animals.state(HUNTER).memory().energy());

        east.animals.drop(PREY, Optional.empty());
        assertEquals(Set.of(), east.step().removed());
        assertThrows(IllegalArgumentException.class, () -> east.animals.state(PREY));
    }

    /** The log's copy of an animal is put while it is on its way out, for example when the move of it is taken back. */
    @Test
    void aDeadAnimalThatIsPutAgainBeforeItIsDroppedStaysDead() {
        caught();
        east.animals.put(PREY, prey(530));
        assertEquals(530, east.animals.state(PREY).position().x);
        assertEquals(Set.of(), east.animals.ids());
        assertEquals(Map.of(), east.step().ran());

        east.animals.drop(PREY, Optional.of(WEST));
        east.dying.clear();
        east.animals.put(PREY, prey(530));
        assertEquals(Set.of(PREY), east.step().ran().keySet());
    }

    @Test
    void theNodeIsToldOfThoseThatRanAndLastAskedHowFarTheyWent() {
        west.animals.put(HUNTER, hunter(500));
        for (int i = 0; i < 4; i++) {
            assertEquals(Set.of(HUNTER), west.step().ran().keySet());
        }
        assertEquals(500 + 4 * 20 * TICK, west.animals.state(HUNTER).position().x, 1e-3);
        assertEquals(4, west.animals.tick());
        assertEquals(List.of("1 [" + HUNTER + "]", "2 [" + HUNTER + "]", "3 [" + HUNTER + "]", "4 [" + HUNTER + "]"),
                     west.watched);
    }

    @Test
    void ABirthThatTheNodeRefusesCostsTheParentNothing() {
        west = new Node(WEST, new Fertile());
        west.animals.put(HUNTER, hunter(500));
        west.step();
        assertEquals(1, west.births.size());
        assertEquals(Set.of(HUNTER), west.animals.ids());
        assertEquals(1000, west.animals.state(HUNTER).memory().energy());

        west.young = Optional.of(YOUNG);
        assertEquals(Set.of(HUNTER), west.step().ran().keySet(), "the young one has not run yet");
        assertEquals(Set.of(HUNTER, YOUNG), west.animals.ids());
        assertEquals(500, west.animals.state(HUNTER).memory().energy());
        assertEquals(west.births.getLast(), west.animals.state(YOUNG));
    }

    @Test
    void aNodeThatHasLeftIsSentNothingAndNothingOfItIsTakenIn() {
        east.animals.put(PREY, prey(520));
        east.step();
        assertEquals(1, east.sent);
        west.members = Set.of(WEST);
        west.animals.put(HUNTER, hunter(500));
        west.step();
        assertEquals(0, west.sent);

        west.members = Set.of(WEST, EAST);
        west.step();
        assertEquals(List.of(1, 0), List.of(west.sent, west.strikes), "a batch from before was taken in");
        east.step();
        west.step();
        assertEquals(List.of(2, 1), List.of(west.sent, west.strikes));
    }

    /** An animal that is only dropped would be gone from the cameras and from the senses until its new node speaks of it. */
    @Test
    void anAnimalThatGoesToAnotherNodeIsShownUntilThatOneShowsIt() {
        west.animals.put(PREY, prey(515));
        west.step();
        var state = west.animals.state(PREY);
        west.animals.drop(PREY, Optional.of(EAST));
        assertEquals(Set.of(), west.animals.ids());
        west.step();
        assertEquals(List.of(PREY), west.shown);
        east.animals.put(PREY, state);
        east.step();
        west.step();
        assertEquals(List.of(), west.shown);
        assertEquals(List.of(PREY), east.shown);

        east.animals.drop(PREY, Optional.empty());
        east.step();
        assertEquals(List.of(), east.shown, "it has left the world");
    }

    @Test
    void whatIsNoBatchIsDropped() {
        west.animals.receive(EAST, new byte[] { 1, 2, 3 });
        west.animals.put(HUNTER, hunter(500));
        assertEquals(Set.of(HUNTER), west.step().ran().keySet());
    }

    @Test
    void aStepOfNoTimeIsNoneAndAnotherLengthIsRefused() {
        west.animals.put(HUNTER, hunter(500));
        var step = west.animals.step(0, west);
        assertEquals(Map.of(), step.ran());
        assertEquals(0, west.animals.tick());
        assertEquals(0, west.sent);
        assertThrows(IllegalArgumentException.class, () -> west.animals.step(0.02, west));
    }

    @Test
    void aWorldThatBeginsFromASaveGoesOnAfterItsTick() {
        west.animals.begin(700);
        west.animals.put(HUNTER, hunter(500));
        west.step();
        assertEquals(701, west.animals.tick());
        assertEquals(List.of("701 [" + HUNTER + "]"), west.watched);

        west.animals.begin(5);
        assertEquals(701, west.animals.tick(), "ticks were used twice");
    }
}
