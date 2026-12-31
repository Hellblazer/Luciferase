// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.MotionIndex;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Item;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Key;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Kind;
import com.hellblazer.luciferase.simulation.animals.local.LocalWorld.*;
import com.hellblazer.luciferase.simulation.behavior.Ecology;

import java.io.IOException;
import java.util.*;
import java.util.zip.CRC32C;

import static com.fasterxml.jackson.databind.DeserializationFeature.*;

/** One local demo at a completed instant. All deadlines use the saved clock, so delay = due - time. */
final class LocalSave {
    private static final String FORMAT = "local-demo-1";
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(FAIL_ON_MISSING_CREATOR_PROPERTIES, FAIL_ON_NULL_FOR_PRIMITIVES,
                FAIL_ON_NUMBERS_FOR_ENUMS, FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .disable(ACCEPT_FLOAT_AS_INT)
        .build();

    private record Save(String format, long crc32c, Inventory inventory) {}
    private record Inventory(Grid grid, long seed, Ecology rules, long reaction, long time,
                             List<Body> bodies, List<Long> retired, SortedMap<Long,Long> retiredAttempts, List<Birth> reserved, List<Long> delivered,
                             List<Outcome> outcomes, List<Input> inputs, List<Item<Action>> pending,
                             EnumMap<Type,Long> counts, long cancellations, long predictions, long meals,
                             boolean tracing, int peak) {}
    private record Outcome(Attempt attempt, boolean won, boolean settled) {}
    private record Body(long id, Kind kind, MotionIndex.State state, Energy energy, long decisions, long checks,
                        long nextBirth, long attempts, long track, long serial, long lastCheck, boolean armed, double margin,
                        EnumMap<Type,Key> timers) {
        Body(LocalWorld w, Agent a) {
            this(a.id, a.kind, w.state(a.id), a.energy, a.decisions, a.checks, a.nextBirth, a.attempts, a.track,
                 a.serial, a.lastCheck, a.armed, a.margin, a.timers);
        }

        void restore(LocalWorld w) throws IOException {
            var a = new Agent(id, Objects.requireNonNull(kind));
            require(id > 0 && w.agents.putIfAbsent(id, a) == null && !w.retired.contains(id), "agent ID");
            require((energy != null) == (kind == Kind.HUNTER) && (energy == null || energy.at(w.time).balance() > 0),
                    "energy");
            require(decisions >= 0 && checks >= 0 && nextBirth >= 0 && attempts >= 0 && serial >= 0
                    && lastCheck <= w.time, "agent counters");
            a.energy = energy;
            a.decisions = decisions;
            a.checks = checks;
            a.nextBirth = nextBirth;
            a.attempts = attempts;
            a.track = track;
            a.serial = serial;
            a.lastCheck = lastCheck;
            a.armed = armed;
            a.margin = margin;
            a.timers.putAll(timers);
            if (state.holding()!=state.geometric())
                require(kind==Kind.OTHER && margin>0 && LocalWorld.withinBand(w.grid,state,state.leg(),w.time,margin), "blocked leg");
            w.index.restore(new LongEntityID(id), state, w.time, margin);
        }
    }

    static byte[] write(LocalWorld w) throws IOException {
        var bodies = w.agents.values().stream().map(a -> new Body(w, a)).toList();
        var outcomes = w.results.keySet().stream()
            .sorted(Comparator.comparingLong(Attempt::hunter).thenComparingLong(Attempt::ordinal))
            .map(a -> new Outcome(a, w.results.get(a), w.settled.contains(a))).toList();
        var data = new Inventory(w.grid, w.seed, w.rules, w.reaction, w.time, bodies,
                                 List.copyOf(w.retired), new TreeMap<>(w.retiredAttempts), w.reservations(), List.copyOf(w.delivered),
                                 outcomes, w.inputs, w.pending(), w.counts, w.cancellations, w.predictions,
                                 w.meals, w.tracing, w.agenda.peak());
        return JSON.writeValueAsBytes(new Save(FORMAT, checksum(data), data));
    }

    private static long checksum(Inventory data) throws IOException {
        var crc = new CRC32C();
        crc.update(JSON.writeValueAsBytes(data));
        return crc.getValue();
    }

    static LocalWorld read(byte[] bytes) throws IOException {
        try {
            var save = JSON.readValue(bytes, Save.class);
            require(FORMAT.equals(save.format), "format");
            var data = save.inventory;
            require(checksum(data) == save.crc32c, "checksum");
            var w = new LocalWorld(data.grid, data.seed, data.rules, Behaviour.demo(), data.reaction, data.time);
            try {
                restore(w, data);
                return w;
            } catch (RuntimeException | IOException e) {
                w.close();
                throw e;
            }
        } catch (RuntimeException e) {
            throw new IOException("Invalid local save", e);
        }
    }

    private static void restore(LocalWorld w, Inventory data) throws IOException {
        w.cancellations = data.cancellations;
        w.predictions = data.predictions;
        w.meals = data.meals;
        w.tracing = data.tracing;
        w.counts.putAll(data.counts);
        w.inputs.addAll(data.inputs);
        for (long id : data.retired) require(id > 0 && w.retired.add(id), "retired ID");
        for (var pair : data.retiredAttempts.entrySet()) {
            require(w.retired.contains(pair.getKey()) && pair.getValue()>0, "retired hunter");
            w.retiredAttempts.put(pair.getKey(),pair.getValue());
        }
        for (var body : data.bodies) body.restore(w);
        for (var a : w.agents.values()) {
            if (a.track == 0) continue;
            var prey = w.agents.get(a.track);
            require(a.kind == Kind.HUNTER && prey != null && prey.kind == Kind.PREY, "tracking");
            prey.followers.add(a.id);
        }
        for (long id : data.delivered) {
            require((w.alive(id) || w.retired.contains(id)) && w.delivered.add(id), "delivered child");
        }
        var children = new HashSet<Long>();
        for (var b : data.reserved) {
            require((w.alive(b.parent()) || w.retired.contains(b.parent())) && !w.alive(b.child())
                    && !w.retired.contains(b.child()) && children.add(b.child())
                    && w.reserved.putIfAbsent(b.parent(), b) == null, "reservation");
        }
        for (var o : data.outcomes) {
            require(w.results.putIfAbsent(o.attempt, o.won) == null, "duplicate result");
            if (o.settled) w.settled.add(o.attempt);
        }
        checkEvents(w, data.pending);
        for (var item : data.pending) w.agenda.post(item);
        require(w.pending().equals(data.pending) && data.peak >= data.pending.size(), "queue order or peak");
        w.agenda.restorePeak(data.peak);
    }

    private static void checkEvents(LocalWorld w, List<Item<Action>> pending) throws IOException {
        var timers = new HashMap<Key,Item<Action>>();
        var deliveries = new HashSet<Birth>();
        var replies = new HashSet<Attempt>();
        var issued = new HashMap<>(w.retiredAttempts);
        for (var a : w.agents.values()) {
            if (a.attempts>0) {
                require(a.kind==Kind.HUNTER,"attempt owner");
                issued.put(a.id,a.attempts);
            }
        }
        var attempts = new HashSet<>(w.results.keySet());
        var commands = new HashMap<Key,Input>();
        long previous = 0;
        for (var input : w.inputs) {
            require(input.admitted() >= previous && input.admitted() <= w.time && input.detail() != null
                    && input.source() != null, "input log");
            previous = input.admitted();
            if (input.source() == Source.COMMAND || input.source() == Source.PUSH) {
                var type = Type.valueOf(input.source().name());
                require(input.decision() != null && input.due() > input.admitted(), "input action");
                if (input.due() > w.time) {
                    var key = new Key(0, type.ordinal(), input.sequence());
                    require(commands.putIfAbsent(key, input) == null, "duplicate input");
                }
            }
        }
        for (var item : pending) {
            var action = item.payload();
            var type = action.type();
            var key = item.key();
            require(item.phase() == type.ordinal() && key.purpose() == item.phase(), "phase");
            switch (type) {
                case COMMAND, PUSH -> {
                    var input = commands.remove(key);
                    require(input != null && input.due() == item.time() && input.target() == item.target()
                            && input.decision().equals(action.decision()), "pending input");
                }
                case BORN -> {
                    var b = action.birth();
                    require(b.equals(w.reserved.get(b.parent())) && b.child() == item.target()
                            && b.due() == item.time(), "birth");
                    deliveries.add(b);
                }
                case STRIKE -> {
                    var a = action.attempt();
                    attempts.add(a);
                    require(a.point() != null && a.prey() == item.target() && a.due() == item.time(), "strike");
                }
                case RESULT -> {
                    var a = action.attempt();
                    require(a.hunter() == item.target() && Objects.equals(w.results.get(a), action.won())
                            && a.due() + w.reaction == item.time() && !w.settled.contains(a), "reply");
                    replies.add(a);
                }
                default -> {
                    var a = w.agents.get(item.target());
                    require(a != null && a.id == key.origin() && key.occurrence() > 0 && key.occurrence() <= a.serial
                            && key.equals(a.timers.get(type)) && timers.putIfAbsent(key, item) == null, "timer");
                    if (type == Type.CROSS || type == Type.END || type == Type.CONTACT)
                        require(action.version() == w.state(a.id).leg().version(), "timer version");
                    if (type == Type.CONTACT) {
                        var hit = action.evidence();
                        require(hit.due() == item.time() && hit.observer().equals(w.state(a.id).leg())
                                && hit.target().equals(w.state(a.track).leg()), "contact evidence");
                    }
                }
            }
        }
        // Retries share the same attempt. Each issued ordinal needs an original strike or outcome.
        var seen = new HashMap<Long,Set<Long>>();
        for (var a : attempts) {
            require(a.ordinal()>0 && a.ordinal()<=issued.getOrDefault(a.hunter(),0L)
                    && (w.alive(a.prey()) || w.retired.contains(a.prey()))
                    && seen.computeIfAbsent(a.hunter(), k -> new HashSet<>()).add(a.ordinal()), "invalid attempt");
        }
        for (var pair : issued.entrySet())
            require(seen.getOrDefault(pair.getKey(),Set.of()).size()==pair.getValue(), "missing strike");
        require(commands.isEmpty() && deliveries.size() == w.reserved.size()
                && replies.size() + w.settled.size() == w.results.size(), "missing delivery");
        for (var a : w.agents.values()) {
            for (var timer : a.timers.entrySet()) {
                var item = timers.get(timer.getValue());
                require(item != null && item.target() == a.id && item.payload().type() == timer.getKey(), "timer link");
            }
            var leg = w.state(a.id).leg();
            require(a.timers.containsKey(Type.CHECK) == (a.kind != Kind.OTHER), "birth check");
            deadline(timers, a, Type.END, leg.end() > w.time ? leg.end() : Long.MAX_VALUE);
            deadline(timers, a, Type.CROSS, w.grid.firstExit(leg, w.time).orElse(Long.MAX_VALUE));
            deadline(timers, a, Type.STARVE, a.energy == null ? Long.MAX_VALUE : a.energy.exhaustion());
        }
    }

    private static void deadline(Map<Key,Item<Action>> timers, Agent a, Type type, long due) throws IOException {
        var item = timers.get(a.timers.get(type));
        require((item == null ? Long.MAX_VALUE : item.time()) == due, type.name());
    }

    private static void require(boolean valid, String field) throws IOException {
        if (!valid) throw new IOException("Invalid local save: " + field);
    }
}
