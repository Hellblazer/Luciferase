/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * The region states that travel beside the log (RDR-025, "Moving a region" and "When a machine dies"): those that this
 * node gave away, held for as long as the maps wait for them, and those that it has received, from a node or in a
 * backup. Like {@link HandoverStates} for single entities it decides nothing: who hosts a region and what its host waits
 * for is read from the {@link PlacementMap}. All of it belongs to one run of the node and goes with that run.
 * <p>
 * The caller tells it of each applied batch ({@link #applied}) before it carries out the batch's effects, passes on what
 * it receives, and then asks {@link #takeUp}. Between a change that makes this node the host and that answer the region
 * does not run ({@link #has}).
 * <p>
 * In a direct world a region that was taken over with a backup is not taken up by {@code takeUp}: its lists are restored
 * and it is started by {@link RegionHandovers}, which says so by {@link #started}. The backups that it is restored from
 * are fetched and held here.
 * <p>
 * Not thread-safe.
 */
public final class RegionStates {

    private static final Logger log = LoggerFactory.getLogger(RegionStates.class);

    /** A state to send, and the host to send it to. */
    public record Send(Digest target, RegionState state) {
    }

    private final Digest                              self;
    private final TreeMap<UUID, RegionState>          held     = new TreeMap<>();
    /** By region and sender: until the move is applied nobody can tell which sender owes the state. */
    private final TreeMap<UUID, Map<Digest, Received>> received = new TreeMap<>();
    /** The backups that this node has fetched, whole, by node, run and tick. */
    private final Map<Digest, TreeMap<Long, TreeMap<Long, Backup>>> backups =
    new TreeMap<>(OwnershipMap.NODE_ORDER);
    /** The epoch at which this node has each region's state. */
    private final TreeMap<UUID, Long>                 taken    = new TreeMap<>();
    /** Entities that came with the mark that they are to leave the world, and their versions. */
    private final TreeMap<String, Long>               removing = new TreeMap<>();
    /** By region, the epoch at which its lacking backup has been logged. */
    private final TreeMap<UUID, Long>                 warned   = new TreeMap<>();

    private record Received(long run, RegionState state) {
    }

    /** @param self the node's member digest */
    public RegionStates(Digest self) {
        this.self = Objects.requireNonNull(self, "self");
    }

    /** An independent copy. What the collections hold is not changed once made and is shared. */
    RegionStates copy() {
        var copy = new RegionStates(self);
        copy.held.putAll(held);
        received.forEach((region, from) -> copy.received.computeIfAbsent(region, r -> senders()).putAll(from));
        backups.forEach((node, runs) -> runs.forEach(
        (run, ofRun) -> copy.backups.computeIfAbsent(node, n -> new TreeMap<>()).put(run, new TreeMap<>(ofRun))));
        copy.taken.putAll(taken);
        copy.removing.putAll(removing);
        copy.warned.putAll(warned);
        return copy;
    }

    private static Map<Digest, Received> senders() {
        return new TreeMap<>(OwnershipMap.NODE_ORDER);
    }

    /**
     * The node applied a batch. A region that it gave away stops here, and its state is held for sending.
     *
     * @param result   what {@link OwnershipMaps#apply} answered
     * @param maps     the node's, with the batch applied
     * @param run      the node's run
     * @param current  what the node's stores hold of a region, before the batch's effects
     * @param entities the states of single entities, before they are told of the batch
     */
    public void applied(ApplyResult result, OwnershipMaps maps, long run,
                        Function<UUID, List<RegionState.Resident>> current, HandoverStates entities) {
        if (!maps.ownership().isCurrent(self, run)) {
            clear();
            return;
        }
        for (var change : result.regions()) {
            var wait = change.now().awaited();
            if (change.moved() && change.from().equals(self) && change.was().isOf(run)
                && !(change.host().equals(self) && change.now().isOf(run))
                && wait != null && !wait.held() && wait.isFor(self, run) && wait.epoch() == change.was().epoch()
                && has(change.region(), change.was())) {
                held.put(change.region(), new RegionState(change.region(), change.was().epoch(),
                                                          present(change.region(), maps, current, entities)));
            }
        }
        prune(maps, run);
    }

    /**
     * The node's maps {@code before} were replaced by a checkpoint's, {@code after}, which delivers no effects. A region
     * that was given away in between is held for sending, if this node had it. To be called before the node brings its
     * stores to the new maps, and before it tells {@code entities} of them.
     */
    public void restored(OwnershipMaps before, OwnershipMaps after, long run,
                         Function<UUID, List<RegionState.Resident>> current, HandoverStates entities) {
        for (var region : after.placement().awaitedFrom(self, run)) {
            var wait = after.placement().hosting(region).orElseThrow().awaited();
            var was = before.placement().hosting(region).orElse(null);
            if (!wait.held() && was != null && was.epoch() == wait.epoch() && was.isOf(run) && has(region, was)
                && before.placement().get(region).orElseThrow().node().equals(self)) {
                held.put(region, new RegionState(region, was.epoch(), present(region, before, current, entities)));
            }
        }
        prune(after, run);
    }

    /**
     * The node's backup now: all that it has at this tick (RDR-025, "Backups"). An entity whose state has not come yet is
     * left out, since what the node's stores have of it is a snapshot.
     *
     * @param tick     the node's; a later backup of the run has a higher one
     * @param current  what the node's stores hold of a region
     * @param entities the states of single entities
     */
    public Backup backup(long tick, OwnershipMaps maps, long run, Function<UUID, List<RegionState.Resident>> current,
                         HandoverStates entities) {
        var regions = new ArrayList<RegionState>();
        for (var region : maps.placement().hostedBy(self, run)) {
            var now = maps.placement().hosting(region).orElseThrow();
            if (has(region, now)) {
                regions.add(new RegionState(region, now.epoch(), present(region, maps, current, entities)));
            }
        }
        return new Backup(self, run, new BackupName(tick, maps.height()), regions, held(), entities.states(),
                          maps.kind() == WorldKind.DIRECT ? maps.bases() : Map.of());
    }

    /** What the node has of the region: not the copy of a snapshot of an entity whose state has not come yet. */
    private static List<RegionState.Resident> present(UUID region, OwnershipMaps maps,
                                                      Function<UUID, List<RegionState.Resident>> current,
                                                      HandoverStates entities) {
        var there = new ArrayList<RegionState.Resident>();
        for (var entity : current.apply(region)) {
            var wait = maps.ownership().awaited(entity.entityId()).orElse(null);
            if (entities.removed(entity.entityId())) {
                there.add(new RegionState.Resident(entity.entityId(), entity.version(), entity.state(), true));
            } else if (wait == null || entities.arrived(entity.entityId(), wait)) {
                there.add(entity);
            }
        }
        return there;
    }

    /** The run is over: nothing that it held counts any more. */
    public void clear() {
        held.clear();
        received.clear();
        backups.clear();
        taken.clear();
        removing.clear();
    }

    /**
     * A region state came in. It may be early: the move it belongs to need not be applied here yet.
     *
     * @param from the sender, from its TLS identity
     * @param run  the sender's run
     * @return whether it was kept
     */
    public boolean receive(Digest from, long run, RegionState state, OwnershipMaps maps) {
        if (from.equals(self) || !useful(from, run, state, maps)) {
            return false;
        }
        received.computeIfAbsent(state.region(), r -> senders())
                .merge(from, new Received(run, state),
                       (was, is) -> is.state().epoch() >= was.state().epoch() ? is : was);
        return true;
    }

    private static boolean useful(Digest from, long run, RegionState state, OwnershipMaps maps) {
        if (maps.ownership().isClosed(from, run)) {
            return false; // what a closed run had comes from its backup
        }
        var now = maps.placement().hosting(state.region()).orElse(null);
        if (now == null || now.isStopped()) {
            return false; // a stopped region has no host that a state could be for
        }
        var wait = now.awaited();
        return wait != null && !wait.held() && wait.isFor(from, run) && wait.epoch() == state.epoch()
               || state.epoch() >= now.epoch();
    }

    /** A backup that a member keeps came in: the node asked for it, because a region waits for it. */
    public void receive(Backup backup) {
        backups.computeIfAbsent(backup.node(), n -> new TreeMap<>())
               .computeIfAbsent(backup.run(), r -> new TreeMap<>())
               .put(backup.name().tick(), backup);
    }

    /**
     * The backups of that run that this node has fetched. It holds each whole for as long as its maps name the run, also
     * when its own regions need it no more: another host of a region of the same run may ask for it. Such a copy does
     * not make it a keeper.
     */
    Collection<Backup> fetched(Digest node, long run) {
        var runs = backups.get(node);
        var ofRun = runs == null ? null : runs.get(run);
        return ofRun == null ? List.of() : List.copyOf(ofRun.values());
    }

    /** The backups that this node needs and does not have: what it is to ask the members for. */
    public List<Hosting.Wait> missing(OwnershipMaps maps, long run) {
        var missing = new ArrayList<Hosting.Wait>();
        for (var region : maps.placement().hostedBy(self, run)) {
            var now = maps.placement().hosting(region).orElseThrow();
            if (!has(region, now) && now.awaited().held() && state(region, now.awaited()) == null
                && missing.stream().noneMatch(w -> w.isFor(now.awaited().from(), now.awaited().run()))) {
                missing.add(now.awaited());
            }
        }
        return missing;
    }

    /**
     * The regions that this node can go on with from now, each returned once. The caller puts the entities into its
     * stores, over what these have. One that the maps give to this node in such a region and that is not among them
     * starts from the snapshot in the map, or from the state that the map awaits. One that is
     * {@link RegionState.Resident#removing} does not run and is to be removed. A region of a direct world that waits for
     * a kept backup is none of these (see the class).
     */
    public List<RegionState> takeUp(OwnershipMaps maps, long run) {
        var ready = new ArrayList<RegionState>();
        for (var region : maps.placement().hostedBy(self, run)) {
            var now = maps.placement().hosting(region).orElseThrow();
            if (has(region, now)) {
                continue;
            }
            if (maps.kind() == WorldKind.DIRECT && keptBackup(now.awaited())) {
                continue; // RegionHandovers restores it, and started() takes it
            }
            var state = state(region, now.awaited());
            if (state != null) {
                taken.put(region, now.epoch());
                var entities = state.entities().stream().filter(e -> counts(e, maps)).toList();
                entities.stream()
                        .filter(RegionState.Resident::removing)
                        .forEach(e -> removing.put(e.entityId(), e.version()));
                ready.add(new RegionState(region, now.epoch(), entities));
            }
        }
        faults(maps, run).forEach(this::warn);
        prune(maps, run);
        return ready;
    }

    /**
     * The regions of a direct world that wait for a backup which this node has and which lacks them. The backup is the
     * confirmed one that the maps name, so it ought to have the region; such a region is not started empty and not run.
     * It is logged, reported here and left waiting: no stop is asked for it, and an operator's command for it comes with
     * increment 7.
     */
    public List<RecoveryFault.LacksRegion> faults(OwnershipMaps maps, long run) {
        var faults = new ArrayList<RecoveryFault.LacksRegion>();
        if (maps.kind() != WorldKind.DIRECT) {
            return faults; // there a region that the backup lacks goes on from what the maps hold
        }
        for (var region : maps.placement().hostedBy(self, run)) {
            var now = maps.placement().hosting(region).orElseThrow();
            var wait = now.awaited();
            if (!keptBackup(wait)) {
                continue;
            }
            named(wait).filter(b -> b.region(region, wait.epoch()).isEmpty())
                       .ifPresent(b -> faults.add(new RecoveryFault.LacksRegion(
                       region, now.epoch(), new BaseName(wait.from(), wait.run(), wait.backup()))));
        }
        return faults;
    }

    /** Once for each region and epoch. */
    private void warn(RecoveryFault.LacksRegion fault) {
        if (!Long.valueOf(fault.epoch()).equals(warned.put(fault.region(), fault.epoch()))) {
            log.error("Fault: the confirmed backup {} lacks the region {}, which this node hosts at epoch {}. That is "
                     + "for good, every new host being given that backup: it will never report, and every region that "
                     + "waits for its report goes on waiting", fault.backup(), fault.region(), fault.epoch());
        }
    }

    /** The backup that the wait names, if it has been fetched. */
    private Optional<Backup> named(Hosting.Wait wait) {
        return fetched(new BaseName(wait.from(), wait.run(), wait.backup()));
    }

    /** That backup, if it has been fetched. */
    public Optional<Backup> fetched(BaseName name) {
        return fetched(name.node(), name.run()).stream().filter(b -> b.name().equals(name.name())).findFirst();
    }

    private static boolean keptBackup(Hosting.Wait wait) {
        return wait != null && wait.held();
    }

    /**
     * A region of a direct world that was taken over with a backup has been started here ({@link RegionHandovers}): from
     * now on the node has it, its backups hold it and {@link #arrived} says so.
     *
     * @throws IllegalStateException the region is not this node's, it waits for no kept backup, or the node has not
     *                               fetched the one that it waits for, or that one lacks it
     */
    public void started(UUID region, OwnershipMaps maps) {
        var now = maps.placement().hosting(region).orElse(null);
        var mine = maps.placement().get(region).map(entry -> entry.node().equals(self)).orElse(false);
        if (!mine || !keptBackup(now.awaited())
            || named(now.awaited()).flatMap(b -> b.region(region, now.awaited().epoch())).isEmpty()) {
            throw new IllegalStateException(
            "the region " + region + " is none that " + self + " can have taken over with a backup that it has");
        }
        taken.put(region, now.epoch());
    }

    /** What there is for the wait. A region that a closed run's backup does not have goes on from what the maps hold. */
    private RegionState state(UUID region, Hosting.Wait wait) {
        if (wait.isNoBackupYet()) {
            return new RegionState(region, wait.epoch(), List.of()); // nobody ran it: it starts empty
        }
        if (!wait.held()) {
            if (wait.from().equals(self)) {
                var own = held.get(region);
                return own != null && own.epoch() == wait.epoch() ? own : null;
            }
            var came = received.getOrDefault(region, Map.of()).get(wait.from());
            return came != null && came.run() == wait.run() && came.state().epoch() == wait.epoch() ? came.state() : null;
        }
        var nothing = new RegionState(region, wait.epoch(), List.of());
        if (wait.backup() == null) {
            return nothing;
        }
        return named(wait).map(b -> b.region(region, wait.epoch()).orElse(nothing)).orElse(null);
    }

    /**
     * Whether a new host takes the entity up from the state: the maps put it on this host at that version, or do not know
     * it and it never moved. The maps may still await its state from the node that it came from: the last host had it, so
     * what that one has is newer ({@link HandoverStates#came}).
     */
    private boolean counts(RegionState.Resident entity, OwnershipMaps maps) {
        var entry = maps.ownership().owned(entity.entityId()).orElse(null);
        if (entry != null) {
            return entry.version() == entity.version() && entry.owner().equals(self);
        }
        return entity.version() == 0 && !entity.removing()
               && maps.ownership().tombstone(entity.entityId()).isEmpty();
    }

    /** Whether the entity is to leave the world: it came so with its region. It does not run, and is to be removed. */
    public boolean removed(String entityId) {
        return removing.containsKey(entityId);
    }

    /** The entities {@link #removed}, in order. */
    List<String> removed() {
        return List.copyOf(removing.keySet());
    }

    /** Whether the region that is hosted like this may run as far as the log says: it is not stopped and waits for nothing. */
    static boolean mayRun(Hosting hosting) {
        return !hosting.isStopped() && hosting.awaited() == null;
    }

    /**
     * Whether this node, the host, holds the region's state. In a world whose entities go through the log it may then run
     * the region. Whether it runs in a direct world is {@link RegionHandovers#runs}; a region that waits for its first
     * backup must not run before its arrival ({@link Hosting.Wait#noBackupYet}).
     */
    public boolean has(UUID region, Hosting hosting) {
        return !hosting.isStopped()
               && (hosting.awaited() == null || Long.valueOf(hosting.epoch()).equals(taken.get(region)));
    }

    /** The regions whose state has come and for which the maps still wait: to be reported once a backup has them. */
    List<RegionArrival> arrived(OwnershipMaps maps, long run) {
        return maps.placement()
                   .hostedBy(self, run)
                   .stream()
                   .map(region -> Map.entry(region, maps.placement().hosting(region).orElseThrow()))
                   .filter(e -> e.getValue().awaited() != null && has(e.getKey(), e.getValue()))
                   .map(e -> new RegionArrival(e.getKey(), e.getValue().epoch()))
                   .toList();
    }

    /** What to send now, again and again: each held state, to the host that the maps name. */
    public List<Send> toSend(OwnershipMaps maps) {
        return held.values()
                   .stream()
                   .map(s -> new Send(maps.placement().get(s.region()).orElseThrow().node(), s))
                   .filter(s -> !s.target().equals(self))
                   .toList();
    }

    /** Whether this node gave the region away and holds its state for sending. */
    public boolean holds(UUID region) {
        return held.containsKey(region);
    }

    /** The states held for sending, for the node's backup. */
    public List<RegionState> held() {
        return List.copyOf(held.values());
    }

    private void prune(OwnershipMaps maps, long run) {
        removing.entrySet().removeIf(e -> maps.ownership()
                                              .owned(e.getKey())
                                              .filter(o -> o.owner().equals(self) && o.version() == e.getValue())
                                              .isEmpty());
        var placement = maps.placement();
        held.values().removeIf(s -> {
            var wait = placement.hosting(s.region()).orElseThrow().awaited();
            return wait == null || wait.held() || !wait.isFor(self, run) || wait.epoch() != s.epoch();
        });
        received.values().forEach(from -> from.entrySet().removeIf(
        e -> !useful(e.getKey(), e.getValue().run(), e.getValue().state(), maps)));
        received.values().removeIf(Map::isEmpty);
        backups.forEach((node, runs) -> runs.keySet().removeIf(r -> !maps.names(node, r)));
        backups.values().removeIf(Map::isEmpty);
        taken.entrySet().removeIf(e -> {
            var now = placement.hosting(e.getKey()).orElseThrow();
            return now.awaited() == null || now.epoch() != e.getValue() || !now.isOf(run)
                   || !placement.get(e.getKey()).orElseThrow().node().equals(self);
        });
    }

    @Override
    public String toString() {
        return "RegionStates[held=" + held + ", received=" + received + ", backups=" + backups + ", taken=" + taken + "]";
    }
}
