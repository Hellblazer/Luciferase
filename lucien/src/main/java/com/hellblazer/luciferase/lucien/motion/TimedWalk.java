package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * Best-first walk over occupied holding keys. The enclosing index supplies its lock and the
 * immutable leg references from its records. Publish one admitted observation per id, expressed
 * in the same frame as the query. A replacement supersedes the old observation even across keys.
 * This structure holds no sampled positions or cached query results.
 */
public final class TimedWalk<ID extends Comparable<? super ID>> {
    public record Hit<ID>(ID id, Vec3 position, double distanceSquared) {}
    public record Stats(long queries, long nodesVisited, long cellsVisited, long legsEvaluated) {}

    private final Map<ID, Long> holding = new HashMap<>();
    private final Comparator<Hit<ID>> order = Comparator.comparingDouble(Hit<ID>::distanceSquared)
                                                         .thenComparing(Hit::id);
    private final LongAdder queries = new LongAdder();
    private final LongAdder nodesVisited = new LongAdder();
    private final LongAdder cellsVisited = new LongAdder();
    private final LongAdder legsEvaluated = new LongAdder();
    private Node<ID> root;

    /** Cumulative counts. Nodes visited counts nodes popped for expansion, including leaves. */
    public Stats stats() {
        return new Stats(queries.sum(), nodesVisited.sum(), cellsVisited.sum(), legsEvaluated.sum());
    }

    public void put(ID id, long holdingKey, Leg leg) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(leg);
        Long previous = holding.put(id, holdingKey);
        if (previous != null && previous != holdingKey) {
            root = root.remove(previous, id);
        }
        root = root == null ? new Node<>(holdingKey, id, leg) : root.put(holdingKey, id, leg);
    }

    public void remove(ID id) {
        Long key = holding.remove(id);
        if (key != null) {
            root = root.remove(key, id);
        }
    }

    public List<Hit<ID>> nearest(Vec3 point, long time, int k, double radius) {
        return search(point, time, k, radius, null);
    }

    public List<Hit<ID>> radius(Vec3 point, long time, double radius) {
        return nearest(point, time, Integer.MAX_VALUE, radius);
    }

    /** Closed spherical sector, including the apex. Heading need not be a unit vector. */
    public List<Hit<ID>> sector(Vec3 point, long time, Vec3 heading, double halfAngleRadians, double reach) {
        if (!(halfAngleRadians >= 0 && halfAngleRadians <= Math.PI)
            || (heading.x() == 0 && heading.y() == 0 && heading.z() == 0)) {
            throw new IllegalArgumentException("Expected a nonzero heading and half-angle in [0, pi]");
        }
        return search(point, time, Integer.MAX_VALUE, reach, new Sector(point, heading, halfAngleRadians));
    }

    public List<Hit<ID>> frustum(Vec3 eye, long time, Frustum3D frustum) {
        return search(eye, time, Integer.MAX_VALUE, Double.POSITIVE_INFINITY, new Camera(frustum.getPlanes()));
    }

    private record Visit<ID>(Node<ID> node, double lowerBound) {}

    private List<Hit<ID>> search(Vec3 point, long time, int k, double radius, View view) {
        Objects.requireNonNull(point);
        if (!(radius >= 0) || k < 0) {
            throw new IllegalArgumentException("Negative k or invalid radius");
        }
        queries.increment();
        if (root == null || k == 0) {
            return List.of();
        }
        double limit = radius * radius;
        var queue = new PriorityQueue<>(Comparator.comparingDouble(Visit<ID>::lowerBound));
        var best = new PriorityQueue<>(order.reversed());
        root.enqueue(queue, point, limit, view);
        int nodes = 0, cells = 0, evaluations = 0;
        // Keep equal lower bounds eligible. A smaller id can still displace the last hit.
        while (!queue.isEmpty() && queue.peek().lowerBound <= limit) {
            var node = queue.remove().node;
            nodes++;
            if (node.legs == null) {
                node.left.enqueue(queue, point, limit, view);
                node.right.enqueue(queue, point, limit, view);
                continue;
            }
            cells++;
            evaluations += node.legs.size();
            for (var entry : node.legs.entrySet()) {
                Vec3 position = entry.getValue().at(time);
                double distance = position.distanceSquared(point);
                if (distance > limit || (view != null && !view.contains(position))) {
                    continue;
                }
                var hit = new Hit<>(entry.getKey(), position, distance);
                if (best.size() == k) {
                    if (order.compare(hit, best.element()) >= 0) {
                        continue;
                    }
                    best.remove();
                }
                best.add(hit);
                if (best.size() == k) {
                    limit = best.element().distanceSquared;
                }
            }
        }
        nodesVisited.add(nodes);
        cellsVisited.add(cells);
        legsEvaluated.add(evaluations);
        var sorted = new ArrayList<>(best);
        sorted.sort(order);
        return sorted;
    }

    private interface View {
        boolean intersects(Node<?> box);
        boolean contains(Vec3 position);
    }

    private record Sector(Vec3 apex, Vec3 heading, double angle) implements View {
        @Override
        public boolean intersects(Node<?> box) {
            // For narrow sectors, reject a box wholly behind the apex. Reach is checked separately.
            return angle > Math.PI / 2 || heading.dot(new Vec3(
                (heading.x() < 0 ? box.minX : box.maxX) - apex.x(),
                (heading.y() < 0 ? box.minY : box.maxY) - apex.y(),
                (heading.z() < 0 ? box.minZ : box.maxZ) - apex.z())) >= 0;
        }

        @Override
        public boolean contains(Vec3 position) {
            Vec3 d = position.minus(apex);
            double dot = heading.dot(d);
            if (angle == Math.PI / 2) {
                return dot >= 0;
            }
            if (angle < Math.PI / 2 && dot < 0) {
                return false;
            }
            if (d.x() == 0 && d.y() == 0 && d.z() == 0) {
                return true;
            }
            double x = heading.y() * d.z() - heading.z() * d.y();
            double y = heading.z() * d.x() - heading.x() * d.z();
            double z = heading.x() * d.y() - heading.y() * d.x();
            return Math.atan2(Math.sqrt(x * x + y * y + z * z), dot) <= angle;
        }
    }

    // Match Frustum3D.containsPoint's float arithmetic and closed planes. Its box test
    // excludes touching boxes, which would prune visible points exactly on a plane.
    private record Camera(Plane3D[] planes) implements View {
        @Override
        public boolean intersects(Node<?> box) {
            for (var p : planes) {
                if (outside(p, p.a() > 0 ? box.minX : box.maxX,
                               p.b() > 0 ? box.minY : box.maxY,
                               p.c() > 0 ? box.minZ : box.maxZ)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public boolean contains(Vec3 position) {
            for (var p : planes) {
                if (outside(p, position.x(), position.y(), position.z())) {
                    return false;
                }
            }
            return true;
        }

        private static boolean outside(Plane3D p, double x, double y, double z) {
            return p.a() * (float) x + p.b() * (float) y + p.c() * (float) z + p.d() > 0;
        }
    }

    // Compressed binary radix tree. A branch stores any representative prefix and its
    // length. Each descent consumes at least one bit, so even sorted inserts are bounded.
    private static final class Node<ID> {
        private final long key;
        private final int prefix;
        private final Map<ID, Leg> legs;
        private Node<ID> left, right;
        private double minX, minY, minZ, maxX, maxY, maxZ;

        Node(long key, ID id, Leg leg) {
            this.key = key;
            prefix = Long.SIZE;
            legs = new HashMap<>();
            legs.put(id, leg);
            refitLeaf();
        }

        Node(int prefix, Node<ID> a, Node<ID> b) {
            this.prefix = prefix;
            key = a.key;
            legs = null;
            left = goesLeft(a.key) ? a : b;
            right = left == a ? b : a;
            refitBranch();
        }

        private boolean goesLeft(long target) {
            return (target & (Long.MIN_VALUE >>> prefix)) == 0;
        }

        Node<ID> put(long target, ID id, Leg leg) {
            int shared = Long.numberOfLeadingZeros(target ^ key);
            if (shared < prefix) {
                return new Node<>(shared, this, new Node<>(target, id, leg));
            }
            if (legs != null) {
                legs.put(id, leg);
                refitLeaf();
                return this;
            }
            if (goesLeft(target)) {
                left = left.put(target, id, leg);
            } else {
                right = right.put(target, id, leg);
            }
            refitBranch();
            return this;
        }

        Node<ID> remove(long target, ID id) {
            if (legs != null) {
                legs.remove(id);
                if (legs.isEmpty()) {
                    return null;
                }
                refitLeaf();
                return this;
            }
            if (goesLeft(target)) {
                left = left.remove(target, id);
                if (left == null) {
                    return right;
                }
            } else {
                right = right.remove(target, id);
                if (right == null) {
                    return left;
                }
            }
            refitBranch();
            return this;
        }

        private void refitBranch() {
            minX = Math.min(left.minX, right.minX);
            minY = Math.min(left.minY, right.minY);
            minZ = Math.min(left.minZ, right.minZ);
            maxX = Math.max(left.maxX, right.maxX);
            maxY = Math.max(left.maxY, right.maxY);
            maxZ = Math.max(left.maxZ, right.maxZ);
        }

        private void refitLeaf() {
            minX = minY = minZ = Double.POSITIVE_INFINITY;
            maxX = maxY = maxZ = Double.NEGATIVE_INFINITY;
            for (var leg : legs.values()) {
                include(leg.origin());
                // A wall stop can snap the final sample to a separately computed contact point.
                if (leg.stop() != null && leg.end() > leg.start()) {
                    include(leg.at(leg.end() - 1));
                }
                include(leg.at(leg.end()));
            }
        }

        private void include(Vec3 p) {
            minX = Math.min(minX, p.x());
            minY = Math.min(minY, p.y());
            minZ = Math.min(minZ, p.z());
            maxX = Math.max(maxX, p.x());
            maxY = Math.max(maxY, p.y());
            maxZ = Math.max(maxZ, p.z());
        }

        void enqueue(PriorityQueue<Visit<ID>> queue, Vec3 p, double limit, View view) {
            double x = Math.max(0, Math.max(minX - p.x(), p.x() - maxX));
            double y = Math.max(0, Math.max(minY - p.y(), p.y() - maxY));
            double z = Math.max(0, Math.max(minZ - p.z(), p.z() - maxZ));
            double bound = x * x + y * y + z * z;
            if (bound <= limit && (view == null || view.intersects(this))) {
                queue.add(new Visit<>(this, bound));
            }
        }
    }
}
