// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;

import java.util.*;

/**
 * Serial source-side publication for a fixed partition. Changes arrive in commit order per entity.
 * Drain only through a closed source instant. Observation latency is applied by the reader.
 */
final class BandPublisher {
    private final Grid grid;
    private final double radius;
    private final double maxSpeed;
    private final Map<Long, Reader> readers = new HashMap<>();
    private final Map<Long, Copy> latest = new HashMap<>();

    /**
     * Slack bounds the observer's actual distance outside its cells. For departure at the
     * first whole millisecond past a margin, include one quantum of observer travel beyond
     * that margin. A waiting observer may require a larger bound.
     */
    BandPublisher(Grid grid, Map<Long, List<Long>> readerCells, double reach, double slack,
                  double maxSpeed, long latency) {
        if (latency <= 0) throw new IllegalArgumentException("nonpositive observation latency");
        this.grid = grid;
        this.maxSpeed = maxSpeed;
        // Subtracting a cell face from a rounded position can lose many ulps of the
        // small difference. Round out at the coordinate scale before pruning or testing
        // membership. Both endpoint evaluations, three axes, the norm and the travel
        // bound contribute error. This expansion only adds readers. Exact filtering
        // still uses the requested reach at the observer.
        double scale = grid.side();
        for (var point : List.of(grid.min(),grid.max())) {
            scale = Math.max(scale,Math.max(Math.abs(point.x()),Math.max(Math.abs(point.y()),Math.abs(point.z()))));
        }
        // An ending contact reads through t - latency - 1 ms, then extrapolates to t.
        double expanded = reach + slack + maxSpeed * (((double) latency + DatedView.QUANTUM_MS) / 1000.0);
        radius = reach >= 0 && slack >= 0
                 ? Math.nextUp(expanded + 64 * Math.ulp(Math.max(scale,expanded))) : Double.NaN;
        readerCells.forEach((id, cells) -> readers.put(id, new Reader(List.copyOf(cells))));
    }

    void replace(Copy change) {
        var previous = latest.get(change.id());
        if (previous != null && (change.date() < previous.date() || change.epoch() < previous.epoch()
            || (change.epoch() == previous.epoch() && (change.owner() != previous.owner()
                                                      || change.generation() < previous.generation())))) {
            throw new IllegalArgumentException("out-of-order source change");
        }
        latest.put(change.id(), change);
        var leg = change.leg();
        boolean broadcast = leg != null && !certified(leg);
        for (var reader : readers.values()) {
            var channel = reader.channels.computeIfAbsent(change.id(), ignored -> new Channel());
            channel.advance(change.date(), reader.ready);
            channel.forecasts.clear();
            if (channel.live && previous.epoch() != change.epoch()) {
                channel.send(previous, change.date(), false);
            }
            if (leg == null || broadcast) {
                channel.update(change, change.date(), broadcast);
            } else {
                long end = Math.max(change.date(), leg.end());
                sweep(reader.cells, channel, change, change.date(), end);
            }
            // Commit the replacement now. Only later band crossings are revocable.
            channel.advance(change.date(), reader.ready);
        }
    }

    private boolean certified(Leg leg) {
        var v = leg.velocity();
        return Double.isFinite(radius) && Double.isFinite(maxSpeed)
               && Math.hypot(Math.hypot(v.x(), v.y()), v.z()) <= maxSpeed;
    }

    /**
     * Bisect only ambiguous intervals. An expanded cell is convex, so two inside endpoints
     * certify the interval. The closest point of the swept box to the cell center gives
     * the box-to-cell distance, a lower bound even for diagonal motion. Recurse in date
     * order so overlapping cells publish once and disconnected cells allow re-entry.
     */
    private void sweep(List<Long> cells, Channel channel, Copy change, long first, long last) {
        var a = change.leg().at(first);
        var b = change.leg().at(last);
        boolean possible = false;
        for (long key : cells) {
            if (grid.distance(a, key) <= radius && grid.distance(b, key) <= radius) {
                channel.update(change, first, true);
                return;
            }
            if (!possible && first < last) {
                var c = grid.center(key);
                var nearest = new Vec3(clamp(c.x(), a.x(), b.x()), clamp(c.y(), a.y(), b.y()),
                                       clamp(c.z(), a.z(), b.z()));
                possible = grid.distance(nearest, key) <= radius;
            }
        }
        if (!possible) {
            channel.update(change, first, false);
            return;
        }
        long mid = first + (last - first) / 2;
        sweep(cells, channel, change, first, mid);
        sweep(cells, channel, change, mid + 1, last);
    }

    private static double clamp(double x, double a, double b) {
        return Math.clamp(x, Math.min(a, b), Math.max(a, b));
    }

    List<Copy> drain(long reader, long through) {
        var destination = readers.get(reader);
        var messages = new ArrayList<Copy>();
        for (var channel : destination.channels.values()) channel.advance(through, destination.ready);
        while (!destination.ready.isEmpty() && destination.ready.peek().date() <= through) {
            messages.add(destination.ready.remove());
        }
        return messages;
    }

    private static final class Reader {
        final List<Long> cells;
        final Map<Long, Channel> channels = new HashMap<>();
        final Queue<Copy> ready = new PriorityQueue<>(Comparator.comparingLong(Copy::date)
            .thenComparingLong(Copy::id).thenComparingLong(Copy::sequence));

        Reader(List<Long> cells) {
            this.cells = cells;
        }
    }

    private static final class Channel {
        final Deque<Copy> forecasts = new ArrayDeque<>();
        boolean live;
        long sequence;

        void advance(long through, Queue<Copy> ready) {
            while (!forecasts.isEmpty() && forecasts.getFirst().date() <= through) {
                var message = forecasts.removeFirst();
                live = message.leg() != null;
                ready.add(message);
            }
        }

        void update(Copy change, long date, boolean inside) {
            boolean published = forecasts.isEmpty() ? live : forecasts.getLast().leg() != null;
            if (inside != published || (inside && date == change.date())) send(change, date, inside);
        }

        void send(Copy change, long date, boolean inside) {
            forecasts.addLast(new Copy(change.id(), change.owner(), change.epoch(), change.generation(),
                                       ++sequence, date, inside ? change.leg() : null));
        }
    }
}
