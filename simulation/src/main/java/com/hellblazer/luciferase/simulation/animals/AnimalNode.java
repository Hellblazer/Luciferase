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
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.consensus.choam.NodeWorld;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * An {@link AnimalWorld} as the world of an ownership node: the node's rules say which animals run here, and its log
 * brings them from node to node. This class carries what the animals of different nodes have to know of each other past the
 * log: after each step it sends every node that has a region a {@link NeighbourBatch}.
 * <p>
 * The node calls everything under its log's lock, but for {@link #receive}, which any thread may call.
 */
public final class AnimalNode implements NodeWorld {

    private static final Logger log = LoggerFactory.getLogger(AnimalNode.class);

    /** Told of each step, after it and under the lock. */
    @FunctionalInterface
    public interface Watch {
        /** @param world not to be changed, nor used later */
        void stepped(long tick, AnimalWorld world, AnimalWorld.Step step);
    }

    private final Digest                       self;
    private final AnimalWorld                  world;
    private final AnimalRegions                regions;
    private final double                       tickSeconds;
    private final BiConsumer<Digest, byte[]>   send;
    private final Watch                        watch;
    /** The newest batch of each node that has not been taken in. */
    private final Map<Digest, NeighbourBatch>  arrived = new ConcurrentHashMap<>();
    /** Those that were eaten or starved, until the node drops them: it may still have to say what they were. */
    private final Map<String, EntityState>     dead    = new HashMap<>();
    private       Set<Digest>                  members = Set.of();
    /** What {@link #cells} was made of. */
    private       List<PlacementEntry>         placement = List.of();
    private       Map<Digest, List<Tet>>       cells   = Map.of();
    private       long                         tick;

    /**
     * @param run       higher at each start of the node, for the others to know its newer batches by
     * @param firstTick the tick before the first step. The random streams of the animals depend on the tick, so a world that
     *                  goes on from a save begins where that ended, or later
     * @param send      gives the bytes to the node's {@link #receive}, soon or never. It is called under the lock and must
     *                  not wait
     */
    public AnimalNode(Digest self, long run, long firstTick, AnimalWorld.Settings settings,
                      Map<EntityType, ? extends EntityBehavior> behaviours, AnimalRegions regions,
                      BiConsumer<Digest, byte[]> send, Watch watch) {
        this.self = Objects.requireNonNull(self, "self");
        this.world = new AnimalWorld(self, run, settings, behaviours);
        this.regions = Objects.requireNonNull(regions, "regions");
        this.tickSeconds = settings.tickSeconds();
        this.send = Objects.requireNonNull(send, "send");
        this.watch = Objects.requireNonNull(watch, "watch");
        this.tick = firstTick;
    }

    /** Takes what another node has sent, which the connection says is {@code from}. Bytes that are no batch are dropped. */
    public void receive(Digest from, byte[] message) {
        NeighbourBatch batch;
        try {
            batch = NeighbourBatchCodec.decode(message);
        } catch (RuntimeException e) {
            log.warn("{} dropped {} bytes from: {}", self, message.length, from, e);
            return;
        }
        if (!from.equals(self)) {
            arrived.merge(from, batch, (was, is) -> is.newerThan(was) ? is : was);
        }
    }

    /** @param seconds 0, or the length of a tick by the settings: the animals know no other */
    @Override
    public Step step(double seconds, Turn turn) {
        if (seconds == 0) {
            return new Step(Map.of(), Set.of());
        }
        if (Math.abs(seconds - tickSeconds) > 1e-6) {
            throw new IllegalArgumentException("a step of " + seconds + " s in a world with ticks of " + tickSeconds);
        }
        hear(turn.members());
        var step = world.step(++tick, turn::mayRun, (young, proposed, parentId) -> turn.create(young, parentId));
        step.eaten().forEach(gone -> dead.put(gone.id(), gone.state()));
        step.starved().forEach(gone -> dead.put(gone.id(), gone.state()));
        tell(turn);

        // The world has asked about some of them again, whether they may be caught. The node counts the last answer.
        var ran = new HashMap<String, Point3d>();
        for (var moved : step.moved()) {
            if (!turn.mayRun(moved.id(), moved.distance())) {
                throw new IllegalStateException("the node changed its mind about " + moved.id() + " within a step");
            }
            ran.put(moved.id(), new Point3d(moved.to()));
        }
        watch.stepped(tick, world, step);
        return new Step(ran, Set.copyOf(dead.keySet()));
    }

    private void hear(Set<Digest> now) {
        for (var member : members) {
            if (!now.contains(member)) {
                world.forget(member);
            }
        }
        members = Set.copyOf(now);
        for (var from : List.copyOf(arrived.keySet())) {
            var batch = arrived.remove(from);
            // one that comes after its sender has left would bring back ghosts that nobody moves
            if (batch != null && members.contains(from)) {
                world.receive(from, batch);
            }
        }
    }

    private void tell(Turn turn) {
        if (!turn.placement().equals(placement)) {
            placement = List.copyOf(turn.placement());
            cells = new HashMap<>();
            placement.forEach(e -> cells.computeIfAbsent(e.node(), n -> new ArrayList<>()).add(e.cell().toTet()));
        }
        var there = new HashMap<>(cells);
        there.keySet().removeIf(node -> !node.equals(self) && !members.contains(node));
        world.batches(there, turn::mayRun).forEach((node, batch) -> send.accept(node, NeighbourBatchCodec.encode(batch)));
    }

    @Override
    public EntityState state(String entityId) {
        var last = dead.get(entityId);
        return last != null ? last : world.state(entityId).orElseThrow(
        () -> new IllegalArgumentException("not here: " + entityId));
    }

    /** One that is dead stays so: the node has not dropped it, and so still has to remove it. */
    @Override
    public void put(String entityId, EntityState state) {
        if (dead.containsKey(entityId)) {
            dead.put(entityId, state);
        } else {
            world.put(entityId, state);
        }
    }

    @Override
    public void drop(String entityId, Optional<Digest> to) {
        if (dead.remove(entityId) == null) {
            to.filter(node -> !node.equals(self))
              .ifPresentOrElse(node -> world.give(entityId, node), () -> world.drop(entityId));
        }
    }

    @Override
    public TetreeKey<?> cellAt(Point3d position) {
        return regions.cellAt(position);
    }

    /** The animals here that live. */
    public Set<String> ids() {
        return world.ids();
    }

    /** Which node had which region at the last step. */
    public List<PlacementEntry> placement() {
        return placement;
    }

    /** The tick of the last step. */
    @Override
    public long tick() {
        return tick;
    }

    /** The random streams go on after the save's tick, so that none of its ticks is used twice. */
    @Override
    public void begin(long tick) {
        this.tick = Math.max(this.tick, tick);
    }
}
