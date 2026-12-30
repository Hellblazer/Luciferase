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
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Intent;
import com.hellblazer.luciferase.simulation.behavior.Offspring;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.Walls;
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.bubble.NeighbourIndex;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;
import com.hellblazer.luciferase.simulation.ghost.TetPointDistance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The animals that one node of a clustered world runs: those of the regions it hosts, and those on their way in or out.
 * It holds their states and steps them, and it tells the other nodes what theirs may sense. Which animals the node holds
 * and may run is not decided here but by the ownership rules; this class asks {@link Rules} and never the log.
 * <p>
 * A tick is {@link #step}, then whatever the node does about animals that changed region, then {@link #batches}, one for
 * each other node, which gives it to {@link #receive}. A step does what a tick of the one-process simulation
 * ({@code PredatorPreyGridSimulation}) does, in the same order and with the same outcome bit for bit if one world holds
 * all animals, or if several do and every batch and every animal that changed region arrives before the next step. The one
 * exception is a prey that another node runs:
 * <p>
 * <b>A catch across a border.</b> Only the node that runs an animal can take it out of the world. So a hunter's strike
 * goes to the prey's node, which decides it in its next step among all strikes on that prey that it has by then (the lowest
 * hunter id takes it), and answers. A prey that has got away from where the hunter saw it is not caught. Until the answer
 * comes, the hunter is sated without a meal. It gets the meal with the answer "caught". With the answer "not caught", or
 * with none for {@link Settings#patience} ticks, it goes on as one that missed. So a lost answer costs a hunter its meal;
 * no prey is taken twice, and none is taken that its node does not run.
 * <p>
 * <b>What a crash undoes.</b> The node goes on from a backup or from the log's snapshot after another has died. An animal
 * then has the state of that moment: a prey caught since is back while its hunter keeps the meal, a hunter's last meal is
 * gone, and one born since is not there. None of that doubles an animal.
 * <p>
 * Not thread-safe: the node calls everything under one lock.
 */
public final class AnimalWorld {

    private static final Logger log = LoggerFactory.getLogger(AnimalWorld.class);

    /** What the node knows about its entities. */
    @FunctionalInterface
    public interface Rules {
        /**
         * Whether the node may run the animal now, if it goes this far. To run it is to compute its behaviour, to move it
         * or to let anything act on it. Asked with 0 about an animal that something is to act on.
         */
        boolean mayRun(String id, double distance);
    }

    /** Names the young. */
    @FunctionalInterface
    public interface Minter {
        /**
         * @param young    as it starts its life
         * @param proposed an id made of the parent's and the tick, for a world that needs no other
         * @param parentId its parent, which is here
         * @return an id that no entity of the world ever had, or nothing if there is no place for it: then it is not born,
         *         and its parent has given it nothing
         */
        Optional<String> id(EntityState young, String proposed, String parentId);
    }

    /**
     * @param seed          of the behaviours' random streams; the same on every node
     * @param worldSize     the world is the cube from 0 to this
     * @param tickSeconds   the length of a step
     * @param topSpeed      the most any animal goes in a second
     * @param distanceLimit how far outside its node's regions an animal may be run; assumed of a node that has not said
     * @param lag           for how many ticks of movement a ghost is sent early, since it is that much older when it is
     *                      used
     * @param patience      for how many ticks the ghosts of a node that has gone silent are kept, a strike waits for its
     *                      answer, and a catch is told to the others
     */
    public record Settings(long seed, float worldSize, Ecology ecology, float tickSeconds, float topSpeed,
                           float distanceLimit, int lag, int patience) {
        public Settings {
            Objects.requireNonNull(ecology, "ecology");
            if (!(worldSize > 0) || !(tickSeconds > 0) || !(topSpeed > 0) || !(distanceLimit >= 0) || lag < 0 || patience < 1) {
                throw new IllegalArgumentException(
                "world size " + worldSize + ", tick " + tickSeconds + ", top speed " + topSpeed + ", distance limit " + distanceLimit + ", lag " + lag
                + ", patience " + patience);
            }
        }
    }

    /** An animal that ran: {@code distance} is what it was asked about with, before any wall. */
    public record Moved(String id, Point3f to, double distance) {}

    /** @param parentId the young one is in the parent's region as far as the node is concerned, wherever it is */
    public record Born(String id, String parentId) {}

    /**
     * What came of a step.
     *
     * @param moved   the animals that ran and are still there. One that is missing here stood still
     * @param born    held by this world from now on
     * @param eaten   see {@link Gone}
     * @param starved likewise
     */
    public record Step(List<Moved> moved, List<Born> born, List<Gone> eaten, List<Gone> starved) {}

    /**
     * An animal that has left the world. This class has forgotten it. If it ever changed node, the log still has it: the
     * node keeps this, asks for the removal until it is applied, and meanwhile neither puts it back nor hands it on as one
     * that lives.
     *
     * @param state its last
     */
    public record Gone(String id, EntityState state) {}

    /** What the sense phase decided for one animal. */
    private static final class Decision {
        private final EntityRecord record;
        private final Vector3f     velocity;
        private final Intent       intent;
        private final double       distance;
        private       BehaviourMemory memory;
        private       boolean      removed;
        private       Point3f      movedTo;

        private Decision(EntityRecord record, Vector3f velocity, BehaviourMemory memory, Intent intent, double distance) {
            this.record = record;
            this.velocity = velocity;
            this.memory = memory;
            this.intent = intent;
            this.distance = distance;
        }
    }

    /** The newest batch of a node, and the step after which it came. */
    private record Heard(NeighbourBatch batch, long at) {}

    private record StrikeKey(Digest node, long run, long number) {}

    /** A strike of one of this world's hunters that another node is to decide. */
    private record Pending(Digest node, NeighbourBatch.Strike strike, BehaviourMemory missed, long since) {}

    private record Given(Digest to, GhostRecord ghost, EntityRecord last, long at) {}

    /** A strike to be decided here: by a hunter of this world ({@code own}) or of another ({@code from}). */
    private record Claim(String preyId, String hunterId, Decision own, Intent.Strike strike, StrikeKey from, Point3f at) {}

    /** A region with the box around it, which most distance tests end at. */
    private record Cell(Tet tet, float lowX, float lowY, float lowZ, float highX, float highY, float highZ) {

        private static Cell of(Tet tet) {
            float lx = Float.MAX_VALUE, ly = Float.MAX_VALUE, lz = Float.MAX_VALUE;
            float hx = -Float.MAX_VALUE, hy = -Float.MAX_VALUE, hz = -Float.MAX_VALUE;
            for (var c : tet.coordinates()) {
                lx = Math.min(lx, c.x);
                ly = Math.min(ly, c.y);
                lz = Math.min(lz, c.z);
                hx = Math.max(hx, c.x);
                hy = Math.max(hy, c.y);
                hz = Math.max(hz, c.z);
            }
            return new Cell(tet, lx, ly, lz, hx, hy, hz);
        }

        /** The squared distance from the cell, or infinity if it is more than {@code limitSquared}. */
        private double distanceSquared(Point3f p, double limitSquared) {
            double dx = Math.max(0, Math.max((double) lowX - p.x, (double) p.x - highX));
            double dy = Math.max(0, Math.max((double) lowY - p.y, (double) p.y - highY));
            double dz = Math.max(0, Math.max((double) lowZ - p.z, (double) p.z - highZ));
            if (dx * dx + dy * dy + dz * dz > limitSquared) {
                return Double.POSITIVE_INFINITY;
            }
            var squared = TetPointDistance.distanceSquared(tet, p.x, p.y, p.z);
            return squared > limitSquared ? Double.POSITIVE_INFINITY : squared;
        }
    }

    private static final float INDEX_CELL = 45f;
    /** Added to the reach of the ghosts, so that no rounding leaves one out that is exactly that far. */
    private static final double TOLERANCE = 0.01;

    private final Digest                          self;
    private final long                            run;
    private final Settings                        settings;
    private final Map<EntityType, EntityBehavior> behaviours = new EnumMap<>(EntityType.class);
    private final double                          reach;
    private final double                          margin;
    /** How far a prey may be from where another node's hunter saw it and still be caught. */
    private final double                          getaway;
    private final TreeMap<String, EntityRecord>   animals    = new TreeMap<>();
    private final TreeMap<Digest, Heard>          heard      = new TreeMap<>();
    /** The last batch of each node that was forgotten, without its content, so that it does not count when it comes again. */
    private final Map<Digest, NeighbourBatch>     forgotten  = new HashMap<>();
    /** By hunter: one has at most one strike open, since it is sated until it is answered. */
    private final TreeMap<String, Pending>        pending    = new TreeMap<>();
    /** The strikes of others that were decided here, for as long as they are in the newest batch of their node. */
    private final Map<StrikeKey, Boolean>         decided    = new HashMap<>();
    /** The animals given to another node that this one has not heard them from yet. */
    private final TreeMap<String, Given>          given      = new TreeMap<>();
    /** The animals taken here, and when. */
    private final Map<String, Long>               eaten      = new HashMap<>();
    private       long                            tick       = Long.MIN_VALUE;
    /** How many steps there were. Whatever has an age here has it in steps. */
    private       long                            steps;
    private       long                            strikes;

    /**
     * @param run higher than any this node had before, and a world is not used in two runs: strikes are numbered within one
     */
    public AnimalWorld(Digest self, long run, Settings settings, Map<EntityType, ? extends EntityBehavior> behaviours) {
        this.self = Objects.requireNonNull(self, "self");
        this.run = run;
        this.settings = Objects.requireNonNull(settings, "settings");
        this.behaviours.putAll(behaviours);
        double sensing = 0;
        for (var behaviour : this.behaviours.values()) {
            sensing = Math.max(sensing, behaviour.sensingRadius());
        }
        reach = sensing + TOLERANCE;
        double step = settings.topSpeed() * settings.tickSeconds();
        margin = settings.lag() * step;
        getaway = (settings.lag() + 1) * step + TOLERANCE;
    }

    // ---------------------------------------------------------------------------------------------
    // The animals held
    // ---------------------------------------------------------------------------------------------

    /** Takes up an animal, or gives the one of that id another state. */
    public void put(String id, EntityState state) {
        if (!behaviours.containsKey(state.type())) {
            throw new IllegalArgumentException("entity " + id + " is of type " + state.type());
        }
        var position = new Point3f(state.position());
        if (!finite(position.x, position.y, position.z)
            || !finite(state.velocity().x, state.velocity().y, state.velocity().z)) {
            throw new IllegalArgumentException("entity " + id + " is at " + position + " with velocity " + state.velocity());
        }
        pending.remove(id);
        given.remove(id);
        eaten.remove(id);
        animals.put(id, new EntityRecord(id, position, state.type(), state.addedBucket(), state.velocity(), state.type(),
                                         state.sensingRadius(), state.memory()));
    }

    /**
     * Gives an animal to another node, which goes on from its state. It is still shown, where it was, until that node shows
     * it: else a hunter would lose sight of its prey each time one changes node.
     *
     * @return its state, as {@link #state} gives it
     */
    public Optional<EntityState> give(String id, Digest to) {
        var animal = animals.get(id);
        var state = drop(id);
        if (animal != null) {
            given.put(id, new Given(to, ghost(animal), animal, steps));
        }
        return state;
    }

    /**
     * Forgets an animal at once.
     *
     * @return its state, as {@link #state} gives it
     */
    public Optional<EntityState> drop(String id) {
        var state = state(id);
        animals.remove(id);
        pending.remove(id);
        return state;
    }

    /**
     * The animal's whole state, to go on from elsewhere. A hunter whose strike is not decided yet has missed as far as this
     * is concerned: whoever goes on from it will not get the answer.
     */
    public Optional<EntityState> state(String id) {
        var record = animals.get(id);
        if (record == null) {
            return Optional.empty();
        }
        var open = pending.get(id);
        var memory = open == null ? record.memory() : missed(open, record.memory());
        return Optional.of(new EntityState(new Point3d(record.position()), record.velocity(), record.type(),
                                           record.sensingRadius(), record.addedBucket(), memory,
                                           EntityState.ContentKind.TYPE, record.type().name()));
    }

    /**
     * What a camera is to see: all that are here, those that stand still included, and those given to another node that
     * does not show them yet, so that none is out of sight on its way.
     */
    public Collection<EntityRecord> shown() {
        var shown = new ArrayList<>(animals.values());
        given.values().forEach(gone -> shown.add(gone.last()));
        return shown;
    }

    public Set<String> ids() {
        return Collections.unmodifiableSet(animals.keySet());
    }

    public boolean holds(String id) {
        return animals.containsKey(id);
    }

    public Optional<Point3f> position(String id) {
        return Optional.ofNullable(animals.get(id)).map(r -> new Point3f(r.position()));
    }

    /** The animals of other nodes that this world's sense at present, by id. */
    public Map<String, GhostRecord> ghosts() {
        var ghosts = new TreeMap<String, GhostRecord>();
        ghostsBySender().forEach((id, seen) -> ghosts.put(id, seen.ghost()));
        return ghosts;
    }

    // ---------------------------------------------------------------------------------------------
    // The other nodes
    // ---------------------------------------------------------------------------------------------

    /** Takes a batch, which the connection says is from {@code from}. One that is not newer than the last is dropped. */
    public void receive(Digest from, NeighbourBatch batch) {
        if (from.equals(self)) {
            throw new IllegalArgumentException("a batch of this node itself");
        }
        var last = heard.containsKey(from) ? heard.get(from).batch() : forgotten.get(from);
        if (last == null || batch.newerThan(last)) {
            heard.put(from, new Heard(batch, steps));
            forgotten.remove(from);
        }
    }

    /** The node has left: nothing more is expected of it. Its ghosts go at once, and come again only with a newer batch. */
    public void forget(Digest node) {
        var last = heard.remove(node);
        if (last != null) {
            forgotten.put(node, new NeighbourBatch(last.batch().run(), last.batch().tick(), 0, List.of(), Set.of(),
                                                   Set.of(), List.of(), List.of(), Set.of()));
        }
        decided.keySet().removeIf(key -> key.node().equals(node));
        given.values().removeIf(g -> g.to().equals(node));
    }

    /**
     * What to tell the other nodes after a step, once the animals that changed region are where they belong.
     *
     * @param regions the cells of the regions of every node that is to hear from this one, and of this node
     */
    public Map<Digest, NeighbourBatch> batches(Map<Digest, List<Tet>> regions, Rules rules) {
        double slack = slack(regions.getOrDefault(self, List.of()));
        var frozen = new HashSet<String>();
        for (var id : animals.keySet()) {
            if (!rules.mayRun(id, 0)) {
                frozen.add(id);
            }
        }
        var batches = new TreeMap<Digest, NeighbourBatch>();
        regions.forEach((node, tets) -> {
            if (!node.equals(self)) {
                batches.put(node, batch(node, tets, slack, frozen));
            }
        });
        return batches;
    }

    private NeighbourBatch batch(Digest node, List<Tet> regions, double slack, Set<String> frozen) {
        var last = heard.get(node);
        double limit = reach + margin + (last == null ? settings.distanceLimit() : last.batch().slack());
        double limitSquared = limit * limit;
        var cells = regions.stream().map(Cell::of).toList();
        var ghosts = new ArrayList<GhostRecord>();
        var still = new HashSet<String>();
        for (var animal : animals.values()) {
            if (within(cells, animal.position(), limitSquared)) {
                ghosts.add(ghost(animal));
                if (frozen.contains(animal.id())) {
                    still.add(animal.id());
                }
            }
        }
        var left = new HashSet<String>();
        given.forEach((id, gone) -> {
            if (!gone.to().equals(node) && within(cells, gone.ghost().position(), limitSquared)) {
                ghosts.add(gone.ghost());
                left.add(id);
            }
        });
        var open = pending.values().stream().filter(p -> p.node().equals(node)).map(Pending::strike).toList();
        var answers = new ArrayList<NeighbourBatch.Answer>();
        if (last != null) {
            for (var strike : last.batch().strikes()) {
                var caught = decided.get(new StrikeKey(node, last.batch().run(), strike.number()));
                if (caught != null) {
                    answers.add(new NeighbourBatch.Answer(last.batch().run(), strike.number(), caught));
                }
            }
        }
        return new NeighbourBatch(run, tick, slack, ghosts, still, left, open, answers, eaten.keySet());
    }

    private static boolean within(List<Cell> cells, Point3f position, double limitSquared) {
        for (var cell : cells) {
            if (cell.distanceSquared(position, limitSquared) != Double.POSITIVE_INFINITY) {
                return true;
            }
        }
        return false;
    }

    private static GhostRecord ghost(EntityRecord animal) {
        return new GhostRecord(animal.id(), animal.position(), animal.velocity(), animal.type());
    }

    /** How far the farthest animal here is outside the node's own regions. */
    private double slack(List<Tet> own) {
        var cells = own.stream().map(Cell::of).toList();
        double farthest = 0;
        for (var animal : animals.values()) {
            double nearest = Double.POSITIVE_INFINITY;
            for (var cell : cells) {
                nearest = Math.min(nearest, cell.distanceSquared(animal.position(), nearest));
                if (nearest == 0) {
                    break;
                }
            }
            if (nearest != Double.POSITIVE_INFINITY) {
                farthest = Math.max(farthest, nearest);
            }
        }
        return Math.sqrt(farthest);
    }

    // ---------------------------------------------------------------------------------------------
    // Step
    // ---------------------------------------------------------------------------------------------

    /**
     * @param tick   higher at every call. The animals' random streams depend on it
     * @param minter names the young
     */
    public Step step(long tick, Rules rules, Minter minter) {
        if (tick <= this.tick) {
            throw new IllegalArgumentException("tick " + tick + " after tick " + this.tick);
        }
        this.tick = tick;
        steps++;
        eaten.values().removeIf(this::old);
        hear();

        var ghosts = ghostsBySender();
        var decisions = sense(ghosts, rules);
        var caught = resolve(decisions, ghosts, rules);
        var starved = starve(decisions);

        var moved = new ArrayList<Moved>();
        for (var decision : decisions.values()) {
            if (!decision.removed) {
                apply(decision);
                if (decision.movedTo != null) {
                    moved.add(new Moved(decision.record.id(), decision.movedTo, decision.distance));
                }
            }
        }
        var born = new ArrayList<Born>();
        for (var decision : decisions.values()) {
            if (decision.intent instanceof Intent.Birth && decision.movedTo != null) {
                bear(decision, minter).ifPresent(born::add);
            }
        }
        return new Step(List.copyOf(moved), List.copyOf(born), caught, starved);
    }

    /** What the others have told since the last step, apart from their ghosts. */
    private void hear() {
        heard.forEach((node, last) -> {
            for (var answer : last.batch().answers()) {
                if (answer.run() == run) {
                    pending.values()
                           .stream()
                           .filter(p -> p.node().equals(node) && p.strike().number() == answer.number())
                           .findFirst()
                           .ifPresent(p -> settle(p, answer.caught()));
                }
            }
        });
        for (var open : List.copyOf(pending.values())) {
            if (old(open.since())) {
                settle(open, false);
            }
        }
        var gone = new HashSet<>(eaten.keySet());
        heard.values().stream().filter(last -> !old(last.at())).forEach(last -> gone.addAll(last.batch().eaten()));
        if (!gone.isEmpty()) {
            animals.replaceAll((id, animal) -> after(gone, animal.type(), animal.memory())
                                               ? remembering(animal, animal.memory().withoutTarget()) : animal);
        }
        given.entrySet().removeIf(entry -> {
            var last = heard.get(entry.getValue().to());
            return gone.contains(entry.getKey()) || old(entry.getValue().at())
                   || last != null && last.batch().ghosts().stream().anyMatch(g -> g.id().equals(entry.getKey()));
        });
        // A strike that its node no longer sends has been settled there.
        var asked = new HashSet<StrikeKey>();
        heard.forEach((node, last) -> last.batch().strikes().forEach(
        s -> asked.add(new StrikeKey(node, last.batch().run(), s.number()))));
        decided.keySet().retainAll(asked);
    }

    private boolean old(long since) {
        return steps - since > settings.patience();
    }

    private static boolean after(Set<String> gone, EntityType type, BehaviourMemory memory) {
        return type == EntityType.PREDATOR && memory.target() != null && gone.contains(memory.target());
    }

    private void settle(Pending open, boolean caught) {
        var id = open.strike().hunterId();
        pending.remove(id);
        animals.computeIfPresent(id, (same, hunter) -> remembering(hunter, caught ? settings.ecology().fed(hunter.memory())
                                                                                  : missed(open, hunter.memory())));
    }

    /** What the hunter remembers if it has not got the prey: that of its strike, but with the energy it has now. */
    private static BehaviourMemory missed(Pending open, BehaviourMemory now) {
        return open.missed().withEnergy(now.energy());
    }

    private static EntityRecord remembering(EntityRecord animal, BehaviourMemory memory) {
        return new EntityRecord(animal.id(), animal.position(), animal.content(), animal.addedBucket(), animal.velocity(),
                                animal.type(), animal.sensingRadius(), memory);
    }

    /**
     * @param standing how far the sender may speak for it: 2 if it runs it, 1 if it holds it, 0 if it has given it away
     * @param at       the step after which it was heard
     */
    private record Seen(GhostRecord ghost, Digest node, int standing, long at) {
        private boolean before(Seen other) {
            return standing != other.standing ? standing > other.standing : at > other.at;
        }
    }

    /**
     * The ghosts of the nodes that are not silent, and of the animals given away, without those of animals held here. An
     * animal that is changing node can be shown by both: the one that may run it counts, then the one that holds it, and
     * of two alike the one heard last.
     */
    private Map<String, Seen> ghostsBySender() {
        var seen = new HashMap<String, Seen>();
        given.forEach((id, gone) -> seen.put(id, new Seen(gone.ghost(), gone.to(), 0, gone.at())));
        heard.forEach((node, last) -> {
            if (old(last.at())) {
                return;
            }
            var batch = last.batch();
            for (var ghost : batch.ghosts()) {
                var id = ghost.id();
                if (!animals.containsKey(id)) {
                    int standing = batch.left().contains(id) ? 0 : batch.frozen().contains(id) ? 1 : 2;
                    seen.merge(id, new Seen(ghost, node, standing, last.at()), (a, b) -> b.before(a) ? b : a);
                }
            }
        });
        return seen;
    }

    private TreeMap<String, Decision> sense(Map<String, Seen> ghosts, Rules rules) {
        var records = new ArrayList<>(animals.values());
        for (var seen : ghosts.values()) {
            var g = seen.ghost();
            records.add(new EntityRecord(g.id(), g.position(), g.type(), 0L, g.velocity(), g.type(), 0f));
        }
        // The prey ask it for their nearest neighbours only.
        var all = new NeighbourIndex(BubbleSnapshot.ofOwned(records, INDEX_CELL), EntityType.PREY);
        var decisions = new TreeMap<String, Decision>();
        for (var animal : animals.values()) {
            if (!rules.mayRun(animal.id(), 0)) {
                continue;
            }
            var perception = Perception.of(all, animal.id(), animal.position(), animal.sensingRadius(), tick,
                                           settings.seed(), animal.memory());
            var velocity = behaviours.get(animal.type()).computeVelocity(perception, new Vector3f(animal.velocity()),
                                                                         settings.tickSeconds());
            double distance = velocity.length() * settings.tickSeconds();
            if (!finite(velocity.x, velocity.y, velocity.z)) {
                log.error("Entity {} refused velocity {} at tick {}; it stands still", animal.id(), velocity, tick);
            } else if (rules.mayRun(animal.id(), distance)) {
                decisions.put(animal.id(), new Decision(animal, velocity, perception.remembered(), perception.intent(),
                                                        distance));
            }
        }
        return decisions;
    }

    /**
     * Settles the strikes on the animals held here, and sends the others on their way. Of the hunters that struck a prey,
     * wherever they are, the one with the lowest id takes it.
     *
     * @return the prey taken
     */
    private List<Gone> resolve(Map<String, Decision> decisions, Map<String, Seen> ghosts, Rules rules) {
        var claims = new ArrayList<Claim>();
        for (var decision : decisions.values()) {
            if (decision.intent instanceof Intent.Strike strike) {
                var hunterId = decision.record.id();
                var ghost = ghosts.get(strike.preyId());
                if (ghost == null) {
                    claims.add(new Claim(strike.preyId(), hunterId, decision, strike, null, null));
                } else {
                    var sent = new NeighbourBatch.Strike(strikes++, hunterId, strike.preyId(), ghost.ghost().position());
                    pending.put(hunterId, new Pending(ghost.node(), sent, strike.missed(), steps));
                }
            }
        }
        heard.forEach((node, last) -> {
            for (var strike : last.batch().strikes()) {
                var key = new StrikeKey(node, last.batch().run(), strike.number());
                if (!decided.containsKey(key)) {
                    claims.add(new Claim(strike.preyId(), strike.hunterId(), null, null, key, strike.at()));
                }
            }
        });
        claims.sort(Comparator.comparing(Claim::preyId).thenComparing(Claim::hunterId));
        var taken = new ArrayList<Gone>();
        for (var claim : claims) {
            var prey = animals.get(claim.preyId());
            boolean caught = prey != null && rules.mayRun(claim.preyId(), 0)
                             && (claim.at() == null || prey.position().distance(claim.at()) <= getaway);
            if (caught) {
                taken.add(remove(claim.preyId(), decisions));
                eaten.put(claim.preyId(), steps);
            }
            if (claim.from() != null) {
                decided.put(claim.from(), caught);
            } else if (caught) {
                claim.own().memory = settings.ecology().fed(claim.own().memory);
            } else {
                claim.own().memory = claim.strike().missed();
            }
        }
        if (!taken.isEmpty()) {
            var gone = taken.stream().map(Gone::id).collect(Collectors.toSet());
            for (var decision : decisions.values()) {
                if (after(gone, decision.record.type(), decision.memory)) {
                    decision.memory = decision.memory.withoutTarget();
                }
            }
        }
        return List.copyOf(taken);
    }

    /** The hunters with nothing left leave the world, but for those that may yet have a meal coming. */
    private List<Gone> starve(Map<String, Decision> decisions) {
        var starved = new ArrayList<Gone>();
        for (var decision : decisions.values()) {
            var id = decision.record.id();
            if (!decision.removed && decision.record.type() == EntityType.PREDATOR && decision.memory.energy() == 0
                && !pending.containsKey(id)) {
                starved.add(remove(id, decisions));
            }
        }
        return List.copyOf(starved);
    }

    private Gone remove(String id, Map<String, Decision> decisions) {
        var gone = new Gone(id, drop(id).orElseThrow());
        var decision = decisions.get(id);
        if (decision != null) {
            decision.removed = true;
        }
        return gone;
    }

    private void apply(Decision decision) {
        var animal = decision.record;
        var from = animal.position();
        var velocity = decision.velocity;
        float seconds = settings.tickSeconds();
        var to = new Point3f(from.x + velocity.x * seconds, from.y + velocity.y * seconds, from.z + velocity.z * seconds);
        Walls.reflect(to, velocity, 0f, settings.worldSize());
        animals.put(animal.id(), new EntityRecord(animal.id(), to, animal.content(), animal.addedBucket(), velocity,
                                                  animal.type(), animal.sensingRadius(), decision.memory));
        decision.movedTo = new Point3f(to);
    }

    private Optional<Born> bear(Decision parent, Minter minter) {
        var type = parent.record.type();
        var parentId = parent.record.id();
        int energy = type == EntityType.PREDATOR ? parent.memory.energy() / 2 : BehaviourMemory.UNSET_ENERGY;
        var young = Offspring.of(settings.seed(), tick, parentId, parent.movedTo, parent.velocity, energy, 0f,
                                 settings.worldSize());
        float sensing = behaviours.get(type).sensingRadius();
        var named = minter.id(new EntityState(new Point3d(young.position()), young.velocity(), type, sensing, 0L,
                                              young.memory(), EntityState.ContentKind.TYPE, type.name()), young.id(),
                              parentId);
        if (named.isEmpty()) {
            return Optional.empty();
        }
        var id = named.get();
        if (animals.containsKey(id)) {
            log.error("No young one of {} at tick {}: the id {} is taken", parentId, tick, id);
            return Optional.empty();
        }
        animals.put(id, new EntityRecord(id, young.position(), type, 0L, young.velocity(), type, sensing, young.memory()));
        if (type == EntityType.PREDATOR) {
            animals.computeIfPresent(parentId, (same, record) -> remembering(record, parent.memory.withEnergy(
            parent.memory.energy() - energy)));
        }
        return Optional.of(new Born(id, parentId));
    }

    private static boolean finite(float x, float y, float z) {
        return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
    }
}
