// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;

import java.util.*;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Item;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Key;
import com.hellblazer.primeMover.api.SimulationException;

/**
 * One fixed region, one scripted resident and one admission slot. Strict common-clock fixture.
 * Caller supplies departure authority and holds dependent controllers before the cut.
 * No transport, takeover, acknowledgement-based release or live migration.
 */
final class BorderTrial<T> implements AutoCloseable {
    enum Phase { INSTALL, MARGIN, CELL, TURN, WORK }
    record Action(Phase phase,long version,Vec3 velocity,long duration) {
        boolean prediction() { return phase==Phase.CELL || phase==Phase.MARGIN; }
    }
    record Step(long time,long region,long id,String action) {}
    record Work(long delay,Key key,Action action) {}
    record Packet<T>(long id,long number,long serial,long from,long to,long cut,Vec3 ending,Leg leg,T payload,List<Work> work) {
        Packet { work = List.copyOf(work); }
    }
    record Image<T>(long time,long id,long serial,T payload,MotionIndex.State state,List<Item<Action>> pending,
                    List<Step> trace,List<Copy> history,boolean open,Packet<T> reservation) {}

    private final Grid grid;
    private final MotionIndex.Region region;
    private final MotionIndex<LongEntityID> index;
    private final List<Step> steps = new ArrayList<>();
    private final List<Copy> changes = new ArrayList<>();
    private Agenda<Action> agenda;
    private long id, serial, lastSend;
    private T payload;
    private boolean open = true;
    private Packet<T> departing, arriving, reservation;
    final TestClock clock;

    BorderTrial(Grid grid,MotionIndex.Region region,TestClock clock) {
        this.grid=grid;
        this.region=region;
        this.clock=clock;
        index=new MotionIndex<>(grid,MotionIndex.Backend.OCTREE,region);
        agenda=new Agenda<>(42,0,this::resolve);
    }

    private LongEntityID key() { return new LongEntityID(id); }
    private long now() { return agenda.now(); }
    private boolean owns(long cell) { return region.owner().applyAsLong(cell)==region.id(); }
    private boolean live() { return id!=0 && index.contains(key()); }
    MotionIndex.State state() { return index.state(key()); }
    List<Step> trace() { return List.copyOf(steps); }
    List<Copy> history() { return List.copyOf(changes); }
    boolean hasPendingWork() { return !agenda.pending().isEmpty(); }
    Optional<Packet<T>> owed() { return Optional.ofNullable(departing); }
    Optional<Packet<T>> retry() {
        if (departing==null || clock.currentTimeMillis()-lastSend<500) return Optional.empty();
        lastSend=clock.currentTimeMillis();
        return owed();
    }

    List<Long> times(String action) {
        return steps.stream().filter(s -> s.action().equals(action)).map(Step::time).toList();
    }
    List<Sighting> local(Vec3 eye,double reach) {
        return index.radius(eye,now(),reach).stream()
            .map(hit -> new Sighting(hit.id().getValue(),region.id(),hit.position())).toList();
    }
    void through(long time) throws SimulationException { agenda.runThrough(time); }

    void open(boolean value) {
        if (id!=0) throw new IllegalStateException("Set fixture gate before starting");
        open=value;
    }

    void start(long entity,Leg leg,T value) {
        if (id!=0 || entity<=0 || leg.start()!=now()) throw new IllegalArgumentException();
        id=entity;
        payload=value;
        index.put(key(),leg);
        record("start");
        publish(leg);
        predict();
    }

    private void record(String action) { steps.add(new Step(now(),region.id(),id,action)); }
    private void publish(Leg leg) {
        long number = arriving==null ? 1 : arriving.number();
        changes.add(new Copy(id,region.id(),number,state().leg().version(),changes.size()+1,now(),leg));
    }

    void work(long at,long token) { input(at,token,new Action(Phase.WORK,0,null,0)); }
    void turn(long at,Vec3 velocity,long duration) {
        input(at,++serial,new Action(Phase.TURN,0,velocity,duration));
    }
    private void input(long at,long token,Action action) {
        if (!live()) throw new IllegalStateException("No executor");
        int phase=action.phase().ordinal();
        agenda.submit(new Item<>(at,phase,id,new Key(id,phase,token),action));
    }

    private void wake(long at,Phase phase,long version) {
        var k=new Key(id,phase.ordinal(),++serial);
        agenda.post(new Item<>(at,phase.ordinal(),id,k,new Action(phase,version,null,0)));
    }

    private void cancelPredictions() {
        for (var item : agenda.pending()) if (item.payload().prediction()) agenda.cancel(item.key());
    }

    private void predict() {
        cancelPredictions();
        var leg=state().leg();
        var face=grid.firstExit(leg,now());
        face.ifPresent(t -> wake(t,Phase.CELL,leg.version()));
        long holding=state().holding();
        var margin=grid.firstMargin(leg,now(),holding,region.margin());
        if (margin.isEmpty()) return;
        long c=margin.getAsLong();
        // A new local holding cell invalidates this calculation. Recompute on that face.
        if (face.isPresent() && face.getAsLong()<=c && owns(grid.key(leg.at(face.getAsLong())))) return;
        if (owns(grid.key(leg.at(c)))) return;
        if (!open && grid.distance(leg.at(c),holding)>region.margin()) c--;
        if (c==now()) freeze();
        else wake(c,Phase.MARGIN,leg.version());
    }

    private void freeze() {
        cancelPredictions();
        index.waitAt(key(),now(),region.margin());
        record("wait");
        publish(state().leg());
    }

    private void resolve(List<Item<Action>> batch) {
        for (var item : batch) {
            var action=item.payload();
            if (action.phase()==Phase.INSTALL) {
                var leg=arriving.leg();
                long cell=grid.key(leg.at(now()));
                index.restore(key(),new MotionIndex.State(leg,cell,cell),now(),0);
                record(arriving.number()==1 ? "born" : "accept");
                publish(leg);
                predict();
                continue;
            }
            if (!live()) return;
            var leg=state().leg();
            if (action.prediction() && leg.version()!=action.version()) continue;
            switch (action.phase()) {
                case MARGIN -> {
                    long to = region.owner().applyAsLong(grid.key(leg.at(now())));
                    if (to==region.id()) throw new IllegalStateException("Stale margin");
                    if (!open) freeze();
                    else {
                        depart(to,batch);
                        return;
                    }
                }
                case CELL -> {
                    index.advance(key(),now(),this::owns,region.margin());
                    record("cell");
                    predict();
                }
                case TURN -> {
                    var next=grid.clip(new Leg(leg.at(now()),action.velocity(),now(),now()+action.duration(),
                                               leg.version()+1,leg.frame()));
                    index.turn(key(),next);
                    record("turn");
                    publish(next);
                    predict();
                }
                case WORK -> record("work "+item.key().occurrence());
                default -> throw new IllegalStateException();
            }
        }
    }

    private void depart(long to,List<Item<Action>> batch) {
        var ending=state().leg().at(now());
        record("finish");
        var work = new ArrayList<Work>();
        // Prime-Mover already admitted ordinary events due exactly at c.
        for (var item : batch) if (item.phase()>=Phase.TURN.ordinal())
            work.add(new Work(0,item.key(),item.payload()));
        for (var item : agenda.pending()) {
            if (item.phase()>=Phase.TURN.ordinal())
                work.add(new Work(item.time()-now(),item.key(),item.payload()));
            if (!agenda.cancel(item.key())) throw new IllegalStateException("Uncancelled wake");
        }
        var packet=new Packet<>(id,2,serial,region.id(),to,now(),ending,state().leg(),payload,work);
        publish(null);
        index.remove(key());
        lastSend=clock.currentTimeMillis();
        departing=packet;
        record("depart");
    }

    /** The reserved child starts with crossing number one and a new geometric filing. */
    Packet<T> reserve(long child,long due,T value) {
        if (!live() || child<=0 || child==id || due<=now() || reservation!=null)
            throw new IllegalStateException("Invalid reservation");
        var point=state().leg().at(now());
        var leg=new Leg(point,new Vec3(0,0,0),due,due,1,state().leg().frame());
        reservation=new Packet<>(child,1,0,region.id(),region.owner().applyAsLong(grid.key(point)),
                                 due,point,leg,value,List.of());
        record("reserve");
        return reservation;
    }

    /** Stage once. Only the INSTALL phase at c can make the record visible. */
    boolean accept(Packet<T> packet) {
        if (id!=0 || packet.to()!=region.id() || packet.cut()<=now()
            || !packet.ending().equals(packet.leg().at(packet.cut())) || !owns(grid.key(packet.ending()))) return false;
        arriving=packet;
        id=packet.id();
        serial=packet.serial();
        payload=packet.payload();
        // This trial has no confirmation channel. Further departures must wait.
        open=false;
        wake(packet.cut(),Phase.INSTALL,0);
        for (var work : packet.work()) {
            var action=work.action();
            agenda.post(new Item<>(Math.addExact(packet.cut(),work.delay()),action.phase().ordinal(),
                                   id,work.key(),action));
        }
        return true;
    }

    /** Local reload before departure only. No recovery or distributed snapshot claim. */
    Image<T> image() {
        if (!live() || arriving!=null) throw new IllegalStateException();
        return new Image<>(now(),id,serial,payload,state(),agenda.pending(),trace(),history(),open,reservation);
    }

    void restore(Image<T> image) {
        if (id!=0) throw new IllegalStateException();
        agenda.close();
        agenda=new Agenda<>(42,image.time(),this::resolve);
        id=image.id();
        serial=image.serial();
        payload=image.payload();
        open=image.open();
        reservation=image.reservation();
        index.restore(key(),image.state(),now(),region.margin());
        steps.addAll(image.trace());
        changes.addAll(image.history());
        image.pending().forEach(agenda::post);
    }

    @Override public void close() { agenda.close(); }
}
