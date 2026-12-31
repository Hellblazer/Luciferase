// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.behavior.Ecology;

import java.util.*;

import static com.hellblazer.luciferase.simulation.animals.local.Behaviour.*;

import com.hellblazer.primeMover.api.SimulationException;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Item;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Key;

/**
 * One controller, no world step. Every command enters a future, still open instant.
 * The controller is the sole writer during runThrough. Other threads see completed cuts only.
 */
public final class LocalWorld implements AutoCloseable {
    public static final long INTERVAL = 50;
    public static final double REACH = 84, CONTACT_RADIUS = 1;
    private static final Vec3 STILL = new Vec3(0,0,0);

    // Ordinals are D8 phases. Do not reorder within a saved format.
    public enum Type { CROSS, CONTACT, END, PUSH, STRIKE, RESULT, DIE, STARVE, BORN, CHECK, COMMAND, DECIDE }
    public record Attempt(long hunter, long ordinal, long prey, Vec3 point, long due) {}
    public record Birth(long parent, long ordinal, long child, Kind kind, Vec3 point, long share, long due) {}
    public record Action(Type type, long version, Decision decision, Contact evidence, Attempt attempt,
                         boolean won, Birth birth) {
        static Action simple(Type type, long version) {
            return new Action(type,version,null,null,null,false,null);
        }
    }
    public record Transition(long time, Type type, long target, Key key, String outcome) {}
    static final class Agent {
        final long id;
        final Kind kind;
        final EnumMap<Type,Key> timers = new EnumMap<>(Type.class);
        final Set<Long> followers = new TreeSet<>();
        Energy energy;
        long decisions, checks, nextBirth, attempts, track, serial, lastCheck = -1;
        double margin;
        boolean armed = true;
        Agent(long id, Kind kind) { this.id = id; this.kind = kind; }
    }

    final Grid grid;
    final long seed;
    final Ecology rules;
    final long reaction;
    final Behaviour behaviour;
    final MotionIndex<LongEntityID> index;
    final Agenda<Action> agenda;
    final NavigableMap<Long,Agent> agents = new TreeMap<>();
    final Map<Attempt,Boolean> results = new HashMap<>();
    final Set<Attempt> settled = new HashSet<>();
    final Map<Long,Long> retiredAttempts = new TreeMap<>();
    final Set<Long> retired = new TreeSet<>();
    final Map<Long,Birth> reserved = new TreeMap<>();
    final Set<Long> delivered = new TreeSet<>();
    final EnumMap<Type,Long> counts = new EnumMap<>(Type.class);
    final List<Transition> trace = new ArrayList<>();
    private final Set<Long> fed = new TreeSet<>();
    long time, cancellations, predictions, meals;
    boolean tracing = true;

    public LocalWorld(Grid grid, long seed, Ecology rules, Behaviour behaviour) {
        this(grid,seed,rules,behaviour,INTERVAL,0);
    }

    public LocalWorld(Grid grid, long seed, Ecology rules, Behaviour behaviour, long reaction, long start) {
        if (reaction < 1 || start < 0) throw new IllegalArgumentException("Invalid clock");
        this.grid = Objects.requireNonNull(grid);
        this.seed = seed;
        this.rules = Objects.requireNonNull(rules);
        this.behaviour = Objects.requireNonNull(behaviour);
        this.reaction = reaction;
        time = start;
        index = MotionIndex.octree(grid);
        agenda = new Agenda<>(seed,start,this::resolve,LocalWorld::logicalKey);
    }

    // A duplicate's envelope must not give a competing strike another place in the draw.
    private static Key logicalKey(Item<Action> item) {
        var action = item.payload();
        if (action.attempt()!=null)
            return new Key(action.attempt().hunter(),item.phase(),action.attempt().ordinal());
        if (action.birth()!=null)
            return new Key(action.birth().parent(),item.phase(),action.birth().ordinal());
        return item.key();
    }


    /** Everything that can come from outside the local deterministic model. */
    public enum Source { COMMAND, PUSH, TIMEOUT, MODE, FAILURE, OVERLOAD, LOAD, MESSAGE }
    public record Input(long admitted,long due,long sequence,long target,Source source,
                        Decision decision,String detail,long skew) {
        public Input {
            Objects.requireNonNull(source);
            Objects.requireNonNull(detail);
            boolean command = source==Source.COMMAND || source==Source.PUSH;
            if (admitted<0 || command!=(decision!=null)
                || command && (!detail.isEmpty() || skew<0 || skew>due || skew>0 && due!=admitted+1) || (command ? due<=admitted : due!=admitted)
                || (source==Source.MODE && !Set.of("strict","real-time").contains(detail)))
                throw new IllegalArgumentException("Invalid local input");
        }
        /** Command skew is the delay from the requested to the effective date. */
        public long requested() { return decision == null ? due : due - skew; }
    }

    public record Frame(long time,List<Seen> agents,long births,long meals) {
        public Frame { agents = List.copyOf(agents); }
    }

    final List<Input> inputs = new ArrayList<>();

    public synchronized Frame frame() {
        var view = agents.values().stream().map(a -> new Seen(a.id,a.kind,at(a.id))).toList();
        return new Frame(time,view,delivered.size(),meals);
    }

    public synchronized void setTracing(boolean enabled) { tracing = enabled; }

    public synchronized byte[] save() throws java.io.IOException {
        if (behaviour!=Behaviour.demo()) throw new java.io.IOException("Unknown local behaviour");
        return LocalSave.write(this);
    }

    public static LocalWorld load(byte[] image) throws java.io.IOException {
        return LocalSave.read(image);
    }

    public synchronized List<Input> inputs() { return List.copyOf(inputs); }

    // Local overload and failure reports are observational. Neither setting adapts model behaviour.
    public synchronized boolean strict() {
        for (var input : inputs.reversed())
            if (input.source()==Source.MODE) return input.detail().equals("strict");
        return false;
    }

    public synchronized void record(Source source,String detail,long skew) {
        inputs.add(new Input(time,time,inputs.size(),0,source,null,detail,skew));
    }

    /** Supply the suffix of the recorded stream after this cut. No wall-clock callback is involved. */
    public synchronized void replay(List<Input> suffix,long through) throws SimulationException {
        for (var input : suffix) {
            if (input.admitted()<time || input.admitted()>through) throw new IllegalArgumentException("Input outside replay");
            if (input.admitted()>time) runThrough(input.admitted());
            if (input.decision()!=null) {
                var type = input.source()==Source.PUSH ? Type.PUSH : Type.COMMAND;
                external(input.sequence(),input.due(),input.target(),type,input.decision(),input.skew());
            } else inputs.add(input);
        }
        runThrough(through);
    }

    /** Local D7 fixture for a completed cut at a blocked departure. No remote executor exists. */
    synchronized void hold(long id,long holding,double limit) {
        var a = agents.get(id);
        var old = leg(id);
        var point = at(id);
        if (a.kind!=Kind.OTHER || !a.followers.isEmpty() || !(limit>0 && Double.isFinite(limit))
            || grid.distance(point,holding)>limit || holding==grid.key(point))
            throw new IllegalArgumentException("Expected an isolated body inside the band");
        var stopped = new Leg(point,STILL,time,time,old.version()+1,old.frame());
        cancel(a,Type.CROSS);
        cancel(a,Type.END);
        index.remove(key(id));
        index.restore(key(id),new MotionIndex.State(stopped,grid.key(point),holding),time,limit);
        a.margin = limit;
    }

    /** First decision delay 0 selects input-only rest. */
    public synchronized void add(long id, Kind kind, Vec3 point, long first) {
        if (time != 0 || first < 0) throw new IllegalArgumentException("Initial conditions only");
        create(id,kind,point,first,0);
    }

    private void create(long id, Kind kind, Vec3 point, long first, long share) {
        if (id <= 0 || agents.containsKey(id) || retired.contains(id))
            throw new IllegalArgumentException("Reused identity " + id);
        var a = new Agent(id,Objects.requireNonNull(kind));
        index.put(key(id),new Leg(point,STILL,time,time,1,List.of()));
        agents.put(id,a);
        if (kind == Kind.HUNTER) {
            a.energy = share == 0 ? Energy.hunter(Ecology.FULL_ENERGY,rules,time,true)
                                  : new Energy(share,0,time).rate(rules,true);
            deadline(a);
        }
        if (kind != Kind.OTHER) timer(a,Type.CHECK,time+INTERVAL,0);
        if (first > 0) timer(a,Type.DECIDE,time+first,0);
    }

    private static LongEntityID key(long id) { return new LongEntityID(id); }
    private Leg leg(long id) { return index.state(key(id)).leg(); }
    private Vec3 at(long id) { return leg(id).at(time); }
    public synchronized Vec3 position(long id) { return at(id); }
    public synchronized MotionIndex.State state(long id) { return index.state(key(id)); }
    public synchronized boolean alive(long id) { return agents.containsKey(id); }
    public synchronized long now() { return time; }
    public synchronized long count(Type type) { return counts.getOrDefault(type,0L); }
    public synchronized long meals() { return meals; }
    public synchronized long births() { return delivered.size(); }
    public synchronized long checks(long id) { return agents.get(id).checks; }
    public synchronized long cancellations() { return cancellations; }
    public synchronized List<Birth> reservations() { return List.copyOf(reserved.values()); }
    public synchronized List<Item<Action>> pending() { return agenda.pending(); }
    public synchronized List<Transition> trace() { return List.copyOf(trace); }
    public synchronized Energy energy(long id) { return agents.get(id).energy.at(time); }

    synchronized void energy(long id, Energy initial) {
        if (time != 0 || initial.asOf()!=0 || agents.get(id).kind != Kind.HUNTER || initial.balance()<=0)
            throw new IllegalArgumentException("Invalid initial energy");
        agents.get(id).energy = initial;
        deadline(agents.get(id));
    }

    public synchronized void command(long sequence,long when,long id,Decision decision) {
        external(sequence,when,id,Type.COMMAND,decision,0);
    }

    public synchronized void push(long sequence,long when,long id,Vec3 velocity,long duration) {
        external(sequence,when,id,Type.PUSH,new Decision(velocity,duration,0,0),0);
    }

    /** A player may be looking at a stale frame. Never reopen an already resolved instant. */
    public synchronized void submitPlayer(long sequence,long requested,long id,Decision decision) {
        if (requested<0) throw new IllegalArgumentException("Negative command date");
        long effective = Math.max(Math.addExact(time,1),requested);
        external(sequence,effective,id,Type.COMMAND,decision,effective-requested);
    }

    private void external(long sequence,long when,long id,Type type,Decision decision,long skew) {
        var source = type==Type.COMMAND ? Source.COMMAND : Source.PUSH;
        if (inputs.stream().anyMatch(x -> x.source()==source && x.sequence()==sequence))
            throw new IllegalArgumentException("Duplicate input");
        if (decision.duration()<0 || decision.nextDelay()<0 || type==Type.PUSH && decision.velocity()==null)
            throw new IllegalArgumentException("Bad input");
        var input = new Input(time,when,sequence,id,source,decision,"",skew);
        var action = new Action(type,0,decision,null,null,false,null);
        agenda.submit(new Item<>(when,type.ordinal(),id,new Key(0,type.ordinal(),sequence),action));
        inputs.add(input);
    }

    synchronized void die(long id,long when) { timer(agents.get(id),Type.DIE,when,0); }

    public synchronized void runThrough(long end) throws SimulationException {
        agenda.runThrough(end);
        time = end;
    }

    @Override public synchronized void close() { agenda.close(); }

    private void timer(Agent a,Type type,long when,long version) {
        schedule(a,a.id,when,Action.simple(type,version),true);
    }

    private void schedule(Agent a,long target,long when,Action action,boolean privateTimer) {
        var type = action.type();
        if (privateTimer) cancel(a,type);
        var k = new Key(a.id,type.ordinal(),++a.serial);
        agenda.post(new Item<>(when,type.ordinal(),target,k,action));
        if (privateTimer) a.timers.put(type,k);
    }

    private void cancel(Agent a,Type type) {
        var old = a.timers.remove(type);
        if (old != null && agenda.cancel(old)) cancellations++;
    }

    private void deadline(Agent a) {
        // The check for an exhausted balance is already in this batch, even after a zero-credit meal.
        if (a.energy.balance()==0) return;
        cancel(a,Type.STARVE);
        var due = a.energy.exhaustion();
        if (due!=Long.MAX_VALUE) timer(a,Type.STARVE,due,0);
    }

    private void account(Agent a) {
        if (a != null && a.energy != null) a.energy = a.energy.at(time);
    }

    private void resolve(List<Item<Action>> batch) {
        time = batch.getFirst().time();
        for (var item : batch) {
            var a = agents.get(item.target());
            account(a);
            if (a != null) a.timers.remove(item.payload().type(),item.key());
        }
        // A meal may create a check even without a timer. Never post same-time work to Prime-Mover.
        for (var item : batch) {
            if (item.phase() > Type.CHECK.ordinal()) finishMeals();
            var result = dispatch(item);
            var type = item.payload().type();
            counts.merge(type,1L,Long::sum);
            if (tracing) trace.add(new Transition(time,type,item.target(),item.key(),result));
        }
        finishMeals();
    }

    private void finishMeals() {
        for (long id : fed) {
            var a = agents.get(id);
            if (a != null) checkBirth(a);
        }
        fed.clear();
    }

    private String dispatch(Item<Action> item) {
        var action = item.payload();
        long id = item.target();
        var a = agents.get(id);
        if (action.type() == Type.STRIKE) return strike(action.attempt());
        if (action.type() == Type.RESULT) return result(action.attempt(),action.won());
        if (action.type() == Type.BORN) return deliver(action.birth());
        if (a == null) return "dead";
        if (action.version()!=0 && leg(id).version()!=action.version()) return "superseded";
        switch (action.type()) {
            case CROSS -> {
                index.advance(key(id),time,k -> true,0);
                a.margin = 0;
                crossing(a);
            }
            case END -> replace(a,STILL,0);
            case CONTACT -> {
                var hit = action.evidence();
                if (!agents.containsKey(a.track) || !leg(a.track).equals(hit.target())) return "withdrawn";
                attempt(a,hit);
            }
            case PUSH -> replace(a,action.decision().velocity(),action.decision().duration());
            case DIE -> kill(a);
            case STARVE -> {
                if (a.energy.balance()==0) kill(a);
            }
            case CHECK -> {
                checkBirth(a);
                timer(a,Type.CHECK,time+INTERVAL,0);
            }
            case DECIDE -> decide(a,behaviour.decide(view(a)));
            case COMMAND -> decide(a,action.decision());
            default -> throw new IllegalStateException("Unexpected action");
        }
        return "applied";
    }

    private View view(Agent a) {
        var position = at(a.id);
        var others = index.radius(position,time,REACH).stream()
            .filter(h -> h.id().getValue()!=a.id)
            .map(h -> new Seen(h.id().getValue(),agents.get(h.id().getValue()).kind,h.position())).toList();
        return new View(seed,a.decisions,time,new Seen(a.id,a.kind,position),leg(a.id).velocity(),others,grid,satiated(a));
    }

    private boolean satiated(Agent a) {
        return a.energy!=null && a.energy.balance() >= rules.satiatedEnergy()*Energy.SCALE;
    }

    private void decide(Agent a, Decision d) {
        if (d.nextDelay()<0 || d.duration()<0) throw new IllegalArgumentException("Negative interval");
        a.decisions++;
        cancel(a,Type.DECIDE);
        if (d.nextDelay()>0) timer(a,Type.DECIDE,time+d.nextDelay(),0);
        var prey = agents.get(d.track());
        long track = a.kind==Kind.HUNTER && !satiated(a) && prey!=null && prey.kind==Kind.PREY ? d.track() : 0;
        if (track != a.track) {
            untrack(a);
            a.track = track;
            if (track!=0) prey.followers.add(a.id);
        }
        if (d.velocity()!=null) replace(a,d.velocity(),d.duration());
        else predict(a);
    }

    private void untrack(Agent a) {
        cancel(a,Type.CONTACT);
        var target = agents.get(a.track);
        if (target!=null) target.followers.remove(a.id);
        a.track = 0;
        a.armed = true;
    }

    private void replace(Agent a, Vec3 velocity, long duration) {
        if (velocity.x()==0 && velocity.y()==0 && velocity.z()==0) velocity = STILL;
        var old = leg(a.id);
        var next = grid.clip(new Leg(at(a.id),velocity,time,Math.addExact(time,duration),
                                      Math.incrementExact(old.version()),old.frame()));
        // A held fixture may stop or turn home. It cannot enter a third cell or leave the band.
        var state = index.state(key(a.id));
        if (state.holding()!=state.geometric() && !withinBand(grid,state,next,time,a.margin))
            next = new Leg(next.origin(),STILL,time,time,next.version(),next.frame());
        if (next.end()==time && !velocity.equals(STILL))
            next = new Leg(next.origin(),STILL,time,time,next.version(),next.frame());
        cancel(a,Type.CROSS);
        cancel(a,Type.END);
        index.turn(key(a.id),next);
        if (a.energy != null) {
            a.energy = a.energy.rate(rules,next.velocity().equals(STILL));
            if (a.energy.balance() > 0) deadline(a);
        }
        crossing(a);
        if (next.end()>time) timer(a,Type.END,next.end(),next.version());
        predict(a);
        for (long follower : a.followers) predict(agents.get(follower));
    }

    static boolean withinBand(Grid grid, MotionIndex.State state, Leg leg, long now, double limit) {
        var exit = grid.firstExit(leg,now);
        if (exit.isPresent()) return grid.key(leg.at(exit.getAsLong())) == state.holding();
        // Distance to the source box is convex on this segment.
        return grid.distance(leg.at(leg.end()),state.holding()) <= limit;
    }

    private void crossing(Agent a) {
        var leg = leg(a.id);
        grid.firstExit(leg,time).ifPresent(due -> {
            predictions++;
            timer(a,Type.CROSS,due,leg.version());
        });
    }

    private void predict(Agent a) {
        cancel(a,Type.CONTACT);
        if (a.track==0) return;
        predictions++;
        var current = leg(a.id);
        var target = leg(a.track);
        if (!a.armed && Contact.separated(current,target,time,CONTACT_RADIUS)) a.armed = true;
        Contact.predict(a.id,current,target,time,CONTACT_RADIUS,a.armed).ifPresent(hit -> {
            if (hit.due()==time) attempt(a,hit);
            else schedule(a,a.id,hit.due(),new Action(Type.CONTACT,current.version(),null,hit,null,false,null),true);
        });
    }

    private void attempt(Agent actor, Contact hit) {
        actor.armed = false;
        var attempt = new Attempt(actor.id,++actor.attempts,actor.track,hit.point(),time+reaction);
        schedule(actor,actor.track,attempt.due(),new Action(Type.STRIKE,0,null,null,attempt,false,null),false);
    }

    private String strike(Attempt attempt) {
        var prior = results.get(attempt);
        if (prior!=null) return prior ? "repeat hit" : "repeat miss";
        var target = agents.get(attempt.prey());
        boolean won = target!=null && target.kind==Kind.PREY
            && at(target.id).distanceSquared(attempt.point()) <= CONTACT_RADIUS*CONTACT_RADIUS;
        results.put(attempt,won);
        if (won) kill(target);
        // Replies outlive both participants. Their source is the attempt, not the victim's private timer.
        var reply = new Action(Type.RESULT,0,null,null,attempt,won,null);
        var resultKey = new Key(attempt.hunter(),Type.RESULT.ordinal(),attempt.ordinal());
        agenda.post(new Item<>(time+reaction,Type.RESULT.ordinal(),attempt.hunter(),resultKey,reply));
        return won ? "captured" : "missed";
    }

    private String result(Attempt attempt, boolean won) {
        if (!Objects.equals(results.get(attempt),won)) throw new IllegalStateException("No matching strike");
        if (!settled.add(attempt)) return "duplicate";
        var a = agents.get(attempt.hunter());
        if (!won || a == null) return "no meal";
        meals++;
        a.energy = a.energy.meal(rules);
        deadline(a);
        if (satiated(a)) untrack(a);
        fed.add(a.id);
        return "fed";
    }

    private void checkBirth(Agent a) {
        if (a.lastCheck==time) return;
        a.lastCheck = time;
        long ordinal = ++a.checks;
        if (reserved.containsKey(a.id)) return;
        var point = at(a.id);
        if (a.energy!=null && !a.energy.eligible(rules,0)) return;
        if (a.kind==Kind.PREY && !Energy.preyBirth(seed,a.id,ordinal,rules,0)) return;
        int nearby = (int) index.radius(point,time,a.kind==Kind.PREY ? 4*CONTACT_RADIUS : REACH).stream()
            .filter(h -> h.id().getValue()!=a.id && agents.get(h.id().getValue()).kind==a.kind).count();
        if (a.energy!=null ? !a.energy.eligible(rules,nearby) : !Energy.preyBirth(seed,a.id,ordinal,rules,nearby))
            return;
        long child = childId(a.id,++a.nextBirth);
        while (occupied(child)) child = child==Long.MAX_VALUE ? 1L<<62 : child+1;
        long share = a.energy==null ? 0 : a.energy.share();
        var birth = new Birth(a.id,a.nextBirth,child,a.kind,point,share,time+reaction);
        if (a.energy!=null) {
            a.energy = a.energy.afterBirth();
            deadline(a);
        }
        reserved.put(a.id,birth);
        schedule(a,child,birth.due(),new Action(Type.BORN,0,null,null,null,false,birth),false);
    }

    private boolean occupied(long id) {
        return agents.containsKey(id) || retired.contains(id)
               || reserved.values().stream().anyMatch(b -> b.child()==id);
    }

    static long childId(long parent,long ordinal) {
        long x = parent + 0x9e3779b97f4a7c15L*ordinal;
        x = (x ^ (x >>> 30))*0xbf58476d1ce4e5b9L;
        x = (x ^ (x >>> 27))*0x94d049bb133111ebL;
        return ((x ^ (x >>> 31)) & Long.MAX_VALUE) | (1L<<62);
    }

    private String deliver(Birth b) {
        if (delivered.contains(b.child())) return "duplicate";
        if (!reserved.remove(b.parent(),b)) throw new IllegalStateException("Unreserved child");
        create(b.child(),b.kind(),b.point(),1,b.share());
        delivered.add(b.child());
        return "born";
    }

    private void kill(Agent a) {
        untrack(a);
        for (long id : List.copyOf(a.followers)) untrack(agents.get(id));
        for (var type : List.copyOf(a.timers.keySet())) cancel(a,type);
        agents.remove(a.id);
        if (a.attempts>0) retiredAttempts.put(a.id,a.attempts);
        retired.add(a.id);
        index.remove(key(a.id));
    }
}
