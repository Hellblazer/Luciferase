/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * All that the viewers of one camera server can see: the entities of the simulation on its machine, and near its viewers
 * those of the other machines, which it asks their camera servers for. It also says which camera server a viewer belongs to.
 * <p>
 * <b>One frame for each of this machine's ticks</b>, with the newest that has come from the others, whose clocks are their own.
 * <p>
 * <b>An entity that changes machine</b> is on both for a while: the old one goes on showing where it left off until the
 * new one runs it. It is then shown where the machine has it that was the last to begin, unless it stands still there and
 * moves on the other: then it has turned back. What the two say comes here on different ways, so the old one may be heard to
 * stop before the new one is heard to begin. An entity that is gone near a border is therefore shown for {@link #HOLD}
 * ticks more.
 * <p>
 * <b>A machine that may no longer run its entities</b>, because others have taken over, is not shown any more, whatever it
 * says: neither another one nor this one ({@link CameraMap}).
 *
 * @author hal.hildebrand
 */
public final class CameraWorld implements CameraFeedReader.Follower, CameraStream.Guide, AutoCloseable {

    /** This far outside its machine's regions, a camera moves to the machine it is on. */
    static final float OVERLAP = 90f;

    /** As many frames as may wait here from another machine, and one for the way. */
    private static final int    HOLD    = 3;
    /** So near to another machine's regions, an entity that is gone may have gone there. */
    private static final float  BORDER  = 64f;
    private static final long   POLL_MS = 250;
    private static final Logger log     = LoggerFactory.getLogger(CameraWorld.class);

    /** What was shown last, and of whom: the entities of the machine at {@code i} end before the index {@code ends[i]}. */
    private record Shown(CameraFrame frame, String[] machines, int[] ends) {
        static final Shown NOTHING = new Shown(null, new String[0], new int[0]);

        String machineOf(int number) {
            int at = frame == null ? -1 : frame.find(number);
            for (int i = 0; at >= 0 && i < ends.length; i++) {
                if (at < ends[i]) {
                    return machines[i];
                }
            }
            return null;
        }
    }

    private final CameraStream             stream;
    private final CameraAreas              areas;
    private final List<CameraPeer>         peers = new ArrayList<>();
    private final ScheduledExecutorService poll;
    private volatile Runnable              wish  = () -> {
    };

    private volatile String    machine;
    private volatile CameraMap map;
    private float              worldSize;
    private long               run;
    private Shown              shown   = Shown.NOTHING;
    /** An entity that more than one machine has: the one it is shown on, and where each has it. */
    private record Double(String on, Map<String, Point3f> at) {}

    /** By number. */
    private Map<Integer, Double> doubles = new HashMap<>();

    /** By number: for how many ticks an entity has been shown that no machine has. */
    private Map<Integer, Integer> held = new HashMap<>();

    /** For a simulation that has the whole world. */
    public CameraWorld(CameraStream stream) {
        this(stream, null, "", List.of(), Clock.system());
    }

    /**
     * @param listener where the camera servers of other machines connect, or null; closed with this
     * @param address  where browsers find this camera server ({@code wss://...}), which the others tell theirs; may be empty
     * @param others   where the camera servers of the other machines listen. This one may be among them
     * @param clock    says when the others are due a sign of life
     */
    public CameraWorld(CameraStream stream, ServerSocket listener, String address, List<InetSocketAddress> others,
                       Clock clock) {
        this.stream = stream;
        stream.guide(this);
        areas = listener == null ? null : new CameraAreas(listener, address, () -> wish.run(), clock);
        others.forEach(at -> peers.add(new CameraPeer(at)));
        peers.forEach(CameraPeer::start);
        if (areas == null && peers.isEmpty()) {
            poll = null;
            return;
        }
        poll = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("camera-world").factory());
        poll.scheduleWithFixedDelay(() -> {
            try {
                ask();
                if (areas != null) {
                    areas.poll();
                }
            } catch (RuntimeException e) {
                log.error("The other camera servers could not be asked", e);
            }
        }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS);
    }

    /** How many camera servers of other machines are connected and show something of this world. */
    public int others() {
        int n = 0;
        for (var peer : peers) {
            var speaker = peer.speaker();
            n += speaker != null && !speaker.machine().equals(machine) ? 1 : 0;
        }
        return n;
    }

    /** The port at which other camera servers connect, or 0. */
    public int areaPort() {
        return areas == null ? 0 : areas.port();
    }

    @Override
    public void onWish(Runnable wish) {
        this.wish = wish;
        stream.onArrival(wish);
    }

    @Override
    public boolean wants() {
        return stream.size() > 0 || areas != null && areas.wanted();
    }

    @Override
    public synchronized void begun(float worldSize, String machine, long run) {
        this.worldSize = worldSize;
        this.machine = machine;
        this.run = run;
        if (areas != null) {
            areas.begun(worldSize, machine, run);
        }
        stream.setWorldSize(worldSize);
    }

    @Override
    public void map(CameraMap map) {
        this.map = map;
        if (areas != null) {
            areas.map(map);
        }
    }

    @Override
    public synchronized void frame(CameraFrame frame) {
        var here = map == null || map.speaks(machine, run) ? frame : CameraFrame.join(frame.tick(), new CameraFrame[0], new int[0][]);
        if (areas != null) {
            areas.publish(here);
        }
        if (stream.size() == 0) {
            forget();
            return;
        }
        ask();
        shown = join(here);
        stream.publish(shown.frame());
    }

    @Override
    public synchronized void ended() {
        if (areas != null) {
            areas.ended();
        }
        stream.close();
        map = null;
        machine = null;
        forget();
    }

    private void forget() {
        shown = Shown.NOTHING;
        doubles.clear();
        held.clear();
    }

    /** Asks the others for what is around the viewers. */
    private void ask() {
        if (!peers.isEmpty()) {
            var area = CameraArea.around(stream.cameras());
            peers.forEach(peer -> peer.ask(area));
        }
    }

    private Shown join(CameraFrame here) {
        var names = new ArrayList<String>();
        var frames = new ArrayList<CameraFrame>();
        var speaking = new HashSet<String>();
        names.add(machine);
        frames.add(here);
        speaking.add(machine);
        for (var peer : peers) {
            var frame = peer.advance();
            var speaker = peer.speaker();
            if (speaker != null && speaker.worldSize() == worldSize && (map == null || map.speaks(speaker.machine(), speaker.run()))
                && speaking.add(speaker.machine()) && frame != null && frame.size > 0) {
                names.add(speaker.machine());
                frames.add(frame);
            }
        }
        hold(frames, names, speaking);
        if (frames.size() == 1) {
            doubles.clear();
            return new Shown(here, new String[] { machine }, new int[] { here.size });
        }

        var left = new boolean[frames.size()][];
        var still = new HashMap<Integer, Double>();
        for (int f = 0; f < left.length; f++) {
            var frame = frames.get(f);
            left[f] = new boolean[frame.size];
            for (int i = 0; i < frame.size; i++) {
                for (int g = 0; g < f && !left[f][i]; g++) {
                    int number = frame.numbers[i];
                    int j = frames.get(g).find(number);
                    if (j < 0 || left[g][j]) {
                        continue;
                    }
                    var at = still.containsKey(number) ? still.get(number).at() : new HashMap<String, Point3f>();
                    at.put(names.get(g), frames.get(g).position(j));
                    at.put(names.get(f), frame.position(i));
                    var one = later(number, names.get(g), names.get(f), at);
                    still.put(number, new Double(one, at));
                    if (one.equals(names.get(f))) {
                        left[g][j] = true;
                    } else {
                        left[f][i] = true;
                    }
                }
            }
        }
        doubles = still;

        var kept = new int[left.length][];
        var ends = new int[left.length];
        int size = 0;
        for (int f = 0; f < left.length; f++) {
            var of = new int[left[f].length];
            int n = 0;
            for (int i = 0; i < of.length; i++) {
                if (!left[f][i]) {
                    of[n++] = i;
                }
            }
            kept[f] = Arrays.copyOf(of, n);
            ends[f] = size += n;
        }
        return new Shown(CameraFrame.join(here.tick(), frames.toArray(CameraFrame[]::new), kept), names.toArray(String[]::new), ends);
    }

    /** Adds what is gone since the last tick and may be on its way to another machine: where it was, and on whom. */
    private void hold(List<CameraFrame> frames, List<String> names, Set<String> speaking) {
        var before = held;
        held = new HashMap<>();
        if (speaking.size() == 1 || shown.frame() == null) {
            return;
        }
        var last = shown.frame();
        var gone = new HashMap<String, List<Integer>>();
        for (int part = 0, i = 0; part < shown.ends().length; part++) {
            var on = shown.machines()[part];
            for (; i < shown.ends()[part]; i++) {
                int number = last.numbers[i];
                if (!speaking.contains(on) || frames.stream().anyMatch(frame -> frame.find(number) >= 0)) {
                    continue;
                }
                int ticks = before.getOrDefault(number, 0) + 1;
                if (ticks <= HOLD && (map == null || map.others(on, last.position(i)) <= BORDER)) {
                    held.put(number, ticks);
                    gone.computeIfAbsent(on, name -> new ArrayList<>()).add(i);
                }
            }
        }
        gone.forEach((on, at) -> {
            frames.add(CameraFrame.join(last.tick(), new CameraFrame[] { last }, new int[][] { at.stream().mapToInt(Integer::intValue).toArray() }));
            names.add(on);
        });
    }

    /** Of two machines that both have an entity, the one that was the last to begin, or the only one on which it moves. */
    private String later(int number, String one, String other, Map<String, Point3f> at) {
        var before = doubles.get(number);
        if (before != null && (one.equals(before.on()) || other.equals(before.on()))) {
            var second = one.equals(before.on()) ? other : one;
            boolean back = at.get(before.on()).equals(before.at().get(before.on())) && before.at().containsKey(second)
                           && !at.get(second).equals(before.at().get(second));
            return back ? second : before.on();
        }
        var alone = shown.machineOf(number);
        if (one.equals(alone)) {
            return other;
        }
        if (other.equals(alone)) {
            return one;
        }
        // Both are new here. Whoever has the region it is in is where it goes.
        return map != null && other.equals(map.nearest(at.get(other), Float.POSITIVE_INFINITY)) ? other : one;
    }

    @Override
    public CameraStream.Place place(Point3f camera) {
        var regions = map;
        var here = machine;
        if (regions == null || here == null || peers.isEmpty()) {
            return CameraStream.Place.HERE;
        }
        double off = regions.distance(here, camera);
        var on = off == 0 ? null : regions.nearest(camera, off);
        if (on != null) {
            for (var peer : peers) {
                var speaker = peer.speaker();
                if (speaker != null && speaker.machine().equals(on) && !speaker.address().isEmpty()) {
                    return new CameraStream.Place(speaker.address(), off > OVERLAP);
                }
            }
        }
        // It is on this machine's part, or the other cannot be reached. This server shows it what is there all the same.
        return CameraStream.Place.HERE;
    }

    @Override
    public List<String> addresses() {
        return peers.stream().map(CameraPeer::address).filter(a -> !a.isEmpty()).toList();
    }

    @Override
    public void close() {
        if (poll != null) {
            poll.shutdownNow();
        }
        if (areas != null) {
            areas.close();
        }
        peers.forEach(CameraPeer::close);
    }
}
