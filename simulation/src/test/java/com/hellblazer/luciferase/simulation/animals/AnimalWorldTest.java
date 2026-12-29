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
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Intent;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two worlds, with a cube each, side by side at x = 512, and animals that go straight on. A hunter strikes the prey it
 * remembers whenever it senses it.
 */
class AnimalWorldTest {

    private static final int               MEAL     = 600_000;
    private static final int               PATIENCE = 10;
    private static final AnimalWorld.Rules FREE     = (id, distance) -> true;
    private static final AnimalWorld.Minter OWN_ID  = (young, proposed, parent) -> Optional.of(proposed);
    private static final Digest            WEST     = SeveralWorlds.node(0);
    private static final Digest            EAST     = SeveralWorlds.node(1);

    private static final String HUNTER = "00000000-0000-0000-0000-000000000002";
    private static final String RIVAL  = "00000000-0000-0000-0000-000000000001";
    private static final String THIRD  = "00000000-0000-0000-0000-000000000003";
    private static final String PREY   = "00000000-0000-0000-0000-000000000009";

    record Straight(float sensingRadius) implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var memory = perception.memory();
            if (memory.target() != null
                && perception.withinRadius(sensingRadius).stream().anyMatch(r -> r.id().equals(memory.target()))) {
                perception.intend(new Intent.Strike(memory.target(), memory));
                perception.remember(new BehaviourMemory(null, 0, 0, 100, 0, memory.energy()));
            }
            return velocity;
        }

        @Override
        public float getAoiRadius() {
            return sensingRadius;
        }

        @Override
        public float getMaxSpeed() {
            return 100;
        }
    }

    private final Map<Digest, List<Tet>> regions = Map.of(WEST, cube(0), EAST, cube(512));
    private final AnimalWorld            west    = world(WEST);
    private final AnimalWorld            east    = world(EAST);
    private       long                   tick;

    private static AnimalWorld world(Digest node) {
        return world(node, 1);
    }

    private static AnimalWorld world(Digest node, long run) {
        return new AnimalWorld(node, run, new AnimalWorld.Settings(1, 1024, Ecology.DEFAULT, 0.05f, 100, 74, 1, PATIENCE),
                               Map.of(EntityType.PREY, new Straight(0), EntityType.PREDATOR, new Straight(100)));
    }

    private static List<Tet> cube(int x) {
        byte level = 0;
        while (Constants.lengthAtLevel(level) != 512) {
            level++;
        }
        var cells = new ArrayList<Tet>();
        for (byte type = 0; type < 6; type++) {
            cells.add(new Tet(x, 0, 0, level, type));
        }
        return cells;
    }

    static EntityState animal(EntityType type, double x, float speed, String target, int energy) {
        return new EntityState(new Point3d(x, 200, 200), new Vector3f(speed, 0, 0), type, type == EntityType.PREY ? 0 : 100,
                               0, new BehaviourMemory(target, target == null ? 0 : 1, 0, 0, 0, energy),
                               EntityState.ContentKind.TYPE, type.name());
    }

    private static EntityState hunter(double x) {
        return animal(EntityType.PREDATOR, x, 0, PREY, 1000);
    }

    private static EntityState prey(double x) {
        return animal(EntityType.PREY, x, 0, null, BehaviourMemory.UNSET_ENERGY);
    }

    private static int energy(AnimalWorld world) {
        return world.state(HUNTER).orElseThrow().memory().energy();
    }

    private AnimalWorld.Step step(AnimalWorld world) {
        return world.step(++tick, FREE, OWN_ID);
    }

    private void tell(AnimalWorld from, Digest sender, AnimalWorld to, Digest receiver) {
        to.receive(sender, from.batches(regions, FREE).get(receiver));
    }

    private void tellWest() {
        tell(east, EAST, west, WEST);
    }

    private void tellEast() {
        tell(west, WEST, east, EAST);
    }

    /** The hunter in the west has struck the prey in the east, and the east knows it. */
    private void strike() {
        west.put(HUNTER, hunter(500));
        east.put(PREY, prey(520));
        step(east);
        tellWest();
        assertTrue(step(west).eaten().isEmpty(), "the west took a prey that it doesn't run");
        tellEast();
    }

    @Test
    void aCatchAcrossTheBorderIsDecidedByThePreysNodeAndAnswered() {
        strike();
        assertEquals(1000, energy(west));
        var eaten = step(east).eaten();
        assertEquals(List.of(PREY), eaten.stream().map(AnimalWorld.Gone::id).toList());
        assertEquals(new Point3d(520, 200, 200), eaten.getFirst().state().position());
        assertFalse(east.holds(PREY));
        tellWest();
        step(west);
        assertEquals(1000 + MEAL, energy(west));
    }

    @Test
    void aStrikeOrAnAnswerThatComesAgainChangesNothing() {
        strike();
        step(east);
        tellEast();
        east.put(PREY, prey(520)); // as a refused removal would have it
        assertTrue(step(east).eaten().isEmpty(), "one strike took two");
        tellWest();
        step(west);
        tellWest();
        step(west);
        assertEquals(1000 + MEAL, energy(west));
    }

    @Test
    void theLowestIdTakesThePreyWhereverItIs() {
        strike();
        east.put(RIVAL, animal(EntityType.PREDATOR, 530, 0, PREY, 7));
        assertEquals(1, step(east).eaten().size());
        assertEquals(7 + MEAL, east.state(RIVAL).orElseThrow().memory().energy());
        tellWest();
        step(west);
        var memory = west.state(HUNTER).orElseThrow().memory();
        assertEquals(1000, memory.energy());
        assertNull(memory.target(), "it is after a prey that is gone");
        assertEquals(0, memory.recovery(), "it has had nothing, so it isn't sated");
    }

    @Test
    void theLowestIdTakesThePreyFromAHunterOfThePreysOwnNodeToo() {
        strike();
        east.put(THIRD, animal(EntityType.PREDATOR, 530, 0, PREY, 7));
        assertEquals(1, step(east).eaten().size());
        assertEquals(7, east.state(THIRD).orElseThrow().memory().energy());
        tellWest();
        step(west);
        assertEquals(1000 + MEAL, energy(west));
    }

    @Test
    void ofTheHuntersOfTwoOtherNodesOneTakesThePrey() {
        strike();
        var other = SeveralWorlds.node(3);
        var strike = new NeighbourBatch.Strike(0, RIVAL, PREY, new Point3f(520, 200, 200));
        east.receive(other, new NeighbourBatch(1, 1, 0, List.of(), Set.of(), Set.of(), List.of(strike), List.of(), Set.of()));
        assertEquals(1, step(east).eaten().size());
        var answers = east.batches(Map.of(WEST, cube(0), EAST, cube(512), other, cube(0)), FREE);
        assertEquals(List.of(new NeighbourBatch.Answer(1, 0, true)), answers.get(other).answers());
        assertEquals(List.of(new NeighbourBatch.Answer(1, 0, false)), answers.get(WEST).answers());
    }

    @Test
    void aNodeThatStartedAgainStrikesAnew() {
        strike();
        step(east);
        east.put(PREY, prey(520));
        step(east);
        var again = world(WEST, 2);
        again.put(HUNTER, hunter(500));
        tell(east, EAST, again, WEST);
        step(again);
        tell(again, WEST, east, EAST);
        assertEquals(1, step(east).eaten().size(), "its first strike was taken for that of its earlier run");
        tell(east, EAST, again, WEST);
        step(again);
        assertEquals(1000 + MEAL, energy(again));
    }

    @Test
    void anAnswerToAnEarlierRunIsNotForThisOne() {
        strike();
        step(east);
        var again = world(WEST, 2);
        again.put(HUNTER, hunter(500));
        var ghost = new GhostRecord(PREY, new Point3f(520, 200, 200), new Vector3f(), EntityType.PREY);
        again.receive(EAST, new NeighbourBatch(1, 0, 0, List.of(ghost), Set.of(), Set.of(), List.of(), List.of(), Set.of()));
        step(again);
        assertEquals(1, again.batches(regions, FREE).get(EAST).strikes().size());
        tell(east, EAST, again, WEST); // answers strike 0 of run 1
        step(again);
        assertEquals(1000, energy(again));
    }

    @Test
    void aForgottenNodeCountsAgainOnlyWithANewerBatch() {
        west.put(HUNTER, hunter(500));
        east.put(PREY, prey(520));
        step(east);
        tellWest();
        step(west);
        var batch = west.batches(regions, FREE).get(EAST);
        assertEquals(1, batch.strikes().size());
        east.receive(WEST, batch);
        assertEquals(Set.of(HUNTER), east.ghosts().keySet());
        east.forget(WEST);
        assertTrue(east.ghosts().isEmpty());
        east.receive(WEST, batch);
        assertTrue(east.ghosts().isEmpty(), "a batch that came twice brought it back");
        assertTrue(step(east).eaten().isEmpty());
        step(west);
        tellEast();
        assertEquals(Set.of(HUNTER), east.ghosts().keySet());
    }

    @Test
    void aPreyThatItsNodeMayNotRunIsNotTaken() {
        strike();
        assertTrue(east.step(++tick, (id, distance) -> !id.equals(PREY), OWN_ID).eaten().isEmpty());
        assertTrue(east.holds(PREY));
        tellWest();
        step(west);
        assertEquals(1000, energy(west));
    }

    @Test
    void aPreyThatHasGotAwayIsNotTaken() {
        strike();
        east.put(PREY, prey(560));
        assertTrue(step(east).eaten().isEmpty());
        assertTrue(east.holds(PREY));
    }

    @Test
    void withNoAnswerTheHunterHasMissed() {
        strike();
        for (int i = 0; i < PATIENCE; i++) {
            step(west);
        }
        assertTrue(west.batches(regions, FREE).get(EAST).strikes().size() == 1, "it gave up too early");
        step(west); // the ghosts of the silent node are gone too, so it doesn't strike again
        assertTrue(west.batches(regions, FREE).get(EAST).strikes().isEmpty());
        assertTrue(west.ghosts().isEmpty());
        assertEquals(PREY, west.state(HUNTER).orElseThrow().memory().target());
    }

    @Test
    void aHunterDoesNotStarveWhileAMealMayBeComing() {
        west.put(HUNTER, animal(EntityType.PREDATOR, 500, 0, PREY, 0));
        east.put(PREY, prey(520));
        step(east);
        tellWest();
        assertTrue(step(west).starved().isEmpty());
        assertTrue(step(west).starved().isEmpty());
        tellEast();
        step(east);
        tellWest();
        assertTrue(step(west).starved().isEmpty());
        assertEquals(MEAL, energy(west));
    }

    @Test
    void aHunterWithNothingLeftStarves() {
        west.put(HUNTER, animal(EntityType.PREDATOR, 500, 0, null, 0));
        assertEquals(List.of(HUNTER), step(west).starved().stream().map(AnimalWorld.Gone::id).toList());
        assertFalse(west.holds(HUNTER));
    }

    @Test
    void aHunterThatChangesNodeBeforeTheAnswerHasMissed() {
        strike();
        var state = west.give(HUNTER, EAST).orElseThrow();
        assertEquals(PREY, state.memory().target());
        assertEquals(0, state.memory().recovery());
        assertTrue(west.batches(regions, FREE).get(EAST).strikes().isEmpty());
    }

    @Test
    void anAnimalGivenAwayIsShownUntilItsNewNodeShowsIt() {
        var other = SeveralWorlds.node(2);
        var three = Map.of(WEST, cube(0), EAST, cube(512), other, cube(0));
        west.put(PREY, prey(515));
        step(west);
        var state = west.give(PREY, EAST).orElseThrow();
        var batches = west.batches(three, FREE);
        assertEquals(Set.of(PREY), batches.get(other).left());
        assertTrue(batches.get(EAST).ghosts().isEmpty(), "it was sent to the node it was given to");
        step(west);
        assertEquals(Set.of(PREY), west.ghosts().keySet(), "the hunters here have lost sight of it");
        assertEquals(List.of(PREY), west.shown().stream().map(r -> r.id()).toList(), "a camera has lost sight of it");
        east.put(PREY, state);
        step(east);
        tellWest();
        step(west);
        assertEquals(Set.of(PREY), west.ghosts().keySet());
        assertTrue(west.shown().isEmpty(), "two nodes show it to the cameras");
        assertTrue(west.batches(three, FREE).get(other).ghosts().isEmpty(), "it is still shown by the node it left");
    }

    @Test
    void theNodeThatRunsAnAnimalSpeaksForIt() {
        var ghosts = new ArrayList<NeighbourBatch>();
        for (int x : new int[] { 515, 516, 517 }) {
            var world = world(EAST);
            world.put(PREY, prey(x));
            world.step(1, FREE, OWN_ID);
            ghosts.add(world.batches(regions, x == 516 ? FREE : (id, distance) -> false).get(WEST));
        }
        for (int running = 1; running < 4; running++) { // whichever node it is, and in whatever order they are looked at
            var seeing = world(WEST);
            for (int i = 1; i < 4; i++) {
                seeing.receive(SeveralWorlds.node(i), ghosts.get(i == running ? 1 : i > running ? 2 : 0));
            }
            assertEquals(516, seeing.ghosts().get(PREY).position().x);
        }
    }

    @Test
    void ofTwoNodesThatRunAnAnimalTheOneHeardLastSpeaksForIt() {
        for (int last = 1; last < 3; last++) {
            var seeing = world(WEST);
            for (int node : new int[] { 3 - last, last }) {
                var ghost = new GhostRecord(PREY, new Point3f(node, 0, 0), new Vector3f(), EntityType.PREY);
                seeing.receive(SeveralWorlds.node(node), new NeighbourBatch(1, 1, 0, List.of(ghost), Set.of(), Set.of(),
                                                                            List.of(), List.of(), Set.of()));
                seeing.step(node == last ? 2 : 1, FREE, OWN_ID);
            }
            assertEquals(last, seeing.ghosts().get(PREY).position().x);
        }
    }

    @Test
    void anOlderBatchIsDroppedAndOneOfALaterRunIsNot() {
        east.put(PREY, prey(520));
        step(east);
        var older = east.batches(regions, FREE).get(WEST);
        east.drop(PREY);
        step(east);
        tellWest();
        west.receive(EAST, older);
        assertTrue(west.ghosts().isEmpty());
        west.receive(EAST, new NeighbourBatch(2, 0, 0, older.ghosts(), Set.of(), Set.of(), List.of(), List.of(), Set.of()));
        assertEquals(Set.of(PREY), west.ghosts().keySet());
    }

    /** The west's hunter senses 100 units, and stands 50 outside its region: it needs what is 150 away from there. */
    @Test
    void ghostsReachAsFarAsTheOtherNodesAnimalsAreOutsideIts() {
        west.put(HUNTER, animal(EntityType.PREDATOR, 562, 0, null, 1000));
        east.put(PREY, prey(655));
        step(west);
        step(east);
        tellEast();
        assertEquals(1, east.batches(regions, FREE).get(WEST).ghosts().size());
        west.drop(HUNTER);
        step(west);
        tellEast();
        assertEquals(0, east.batches(regions, FREE).get(WEST).ghosts().size());
    }

    @Test
    void anAnimalThatMayNotRunStandsStill() {
        west.put(PREY, animal(EntityType.PREY, 100, 20, null, BehaviourMemory.UNSET_ENERGY));
        var asked = new ArrayList<Double>();
        var step = west.step(++tick, (id, distance) -> {
            asked.add(distance);
            return distance == 0;
        }, OWN_ID);
        assertTrue(step.moved().isEmpty());
        assertEquals(List.of(0.0, 1.0), asked);
        assertEquals(100, west.position(PREY).orElseThrow().x);
        assertEquals(1, step(west).moved().size());
        assertEquals(101, west.position(PREY).orElseThrow().x);
    }
}
