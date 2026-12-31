package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;

import java.util.List;

/** A decision uses one snapshot. Only the simulation installs the chosen leg. */
@FunctionalInterface
public interface Behaviour {
    enum Kind { HUNTER, PREY, OTHER }

    record Seen(long id, Kind kind, Vec3 position) {}

    /** Ordinal counts this animal's decisions. Time is in simulation milliseconds. */
    record View(long seed, long ordinal, long time, Seen self, Vec3 velocity, List<Seen> neighbours, Grid grid,
                boolean satiated) {
        public View(long seed,long ordinal,long time,Seen self,Vec3 velocity,List<Seen> neighbours,Grid grid) {
            this(seed,ordinal,time,self,velocity,neighbours,grid,false);
        }
        public View {
            neighbours = List.copyOf(neighbours);
        }
    }

    /**
     * Velocity in units per second, or null to keep the current leg. Duration and nextDelay are in
     * milliseconds. A zero delay waits for input. Track is the prey ID to watch, or zero for none.
     */
    record Decision(Vec3 velocity, long duration, long nextDelay, long track) {}

    Decision decide(View view);

    /** Chase or flee the nearest opponent. Without one, follow the current heading with a random turn. */
    static Behaviour demo() { return DEMO; }

    Behaviour DEMO = view -> {
            var self = view.self();
            var here = self.position();
            var target = nearest(view);
            boolean hunter = self.kind() == Kind.HUNTER;
            double speed = hunter ? DemoScale.HUNTER_CRUISE : DemoScale.PREY_CRUISE;
            Vec3 heading;
            boolean wandering = target == null || target.position().equals(here);
            if (wandering) {
                var turn = new Vec3(draw(view, 'x'), draw(view, 'y'), draw(view, 'z'));
                heading = view.velocity().plus(turn.times(0.4 * speed));
            } else {
                heading = hunter ? target.position().minus(here) : here.minus(target.position());
                speed = hunter ? DemoScale.HUNTER_BURST : DemoScale.PREY_BURST;
            }

            long delay = 50 + (long) (25 * (1 + draw(view, 't')));
            long duration = delay + 1; // Keep the current heading available at the next decision.
            // Limit travel in small worlds so the turn away from one face cannot hit its opposite.
            var grid = view.grid();
            speed = Math.min(speed, grid.side() * 100 / duration);
            // A pursuing hunter can reach its prey before a wall. Grid.clip stops any overshoot.
            if (wandering || !hunter) {
                double reach = speed * duration / 1000.0;
                var lo = grid.min();
                var hi = grid.max();
                heading = new Vec3(inward(heading.x(), here.x(), lo.x(), hi.x(), reach),
                                   inward(heading.y(), here.y(), lo.y(), hi.y(), reach),
                                   inward(heading.z(), here.z(), lo.z(), hi.z(), reach));
            }
            double length = Math.sqrt(heading.dot(heading));
            var velocity = length == 0 ? heading : heading.times(speed / length);
            return new Decision(velocity, duration, delay, hunter && target != null ? target.id() : 0);
    };

    private static Seen nearest(View view) {
        Kind kind = view.self().kind();
        if (kind == Kind.OTHER || view.satiated()) {
            return null;
        }
        Kind opponent = kind == Kind.HUNTER ? Kind.PREY : Kind.HUNTER;
        Seen best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (var neighbour : view.neighbours()) {
            if (neighbour.kind() == opponent) {
                double d = view.self().position().distanceSquared(neighbour.position());
                if (best == null || d < distance || (d == distance && neighbour.id() < best.id())) {
                    best = neighbour;
                    distance = d;
                }
            }
        }
        return best;
    }

    private static double inward(double component, double position, double low, double high, double reach) {
        if (position - low <= reach) {
            return Math.abs(component);
        }
        return high - position <= reach ? -Math.abs(component) : component;
    }

    /** Each purpose has its own draw in [-1, 1), independent of branch and event order. */
    private static double draw(View view, char purpose) {
        long animal = mix(view.seed() + 0x9E3779B97F4A7C15L) ^ view.self().id();
        long occurrence = mix(mix(animal) + view.ordinal());
        return (mix(occurrence ^ purpose) >>> 11) * 0x1.0p-52 - 1;
    }

    /** SplitMix64 finalizer, as in the tick demo's Perception. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
