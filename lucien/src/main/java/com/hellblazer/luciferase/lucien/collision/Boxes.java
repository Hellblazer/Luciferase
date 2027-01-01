// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;

import javax.vecmath.Point3f;
import java.util.function.IntConsumer;
import java.util.function.IntToDoubleFunction;

/**
 * A fixed set of axis-aligned boxes, searched through lucien's {@link SFCArrayIndex}. The index holds no negative
 * coordinate and nothing at 2^21 or beyond, so the boxes are put in it moved and scaled. What a search gives is every
 * box it must and perhaps a few more: each caller tests exactly, in the coordinates it has. A handful of boxes is gone
 * through one by one, with no index built.
 */
final class Boxes {

    private static final int    FEW   = 32;
    private static final byte   LEVEL = 10;
    /** The index's coordinates run from 1 to just over this. */
    private static final double SPAN  = 1 << 20;

    private final double[][]                                low;
    private final double[][]                                high;
    private final double[]                                  origin = new double[3];
    private final double                                    scale;
    private final SFCArrayIndex<LongEntityID, Integer> index;

    Boxes(double[][] low, double[][] high) {
        this.low = low;
        this.high = high;
        if (low.length <= FEW) {
            index = null;
            scale = 1;
            return;
        }
        var width = 0.0;
        for (var k = 0; k < 3; k++) {
            var from = Double.POSITIVE_INFINITY;
            var to = Double.NEGATIVE_INFINITY;
            for (var i = 0; i < low.length; i++) {
                from = Math.min(from, low[i][k]);
                to = Math.max(to, high[i][k]);
            }
            origin[k] = from;
            width = Math.max(width, to - from);
        }
        scale = width > 0 ? SPAN / width : 1; // all at one point: there is nothing to scale
        index = new SFCArrayIndex<>(new SequentialLongIDGenerator());
        for (var i = 0; i < low.length; i++) {
            var centre = new Point3f((float) into(0, (low[i][0] + high[i][0]) / 2),
                                     (float) into(1, (low[i][1] + high[i][1]) / 2),
                                     (float) into(2, (low[i][2] + high[i][2]) / 2));
            index.insert(new LongEntityID(i), centre, LEVEL, i,
                         new EntityBounds(new Point3f(down(into(0, low[i][0])), down(into(1, low[i][1])),
                                                      down(into(2, low[i][2]))),
                                          new Point3f(up(into(0, high[i][0])), up(into(1, high[i][1])),
                                                      up(into(2, high[i][2])))));
        }
    }

    private double into(int axis, double x) {
        return 1 + (x - origin[axis]) * scale;
    }

    private static float down(double x) {
        return Math.max(0, Math.nextDown(Math.nextDown((float) x)));
    }

    private static float up(double x) {
        return Math.nextUp(Math.nextUp((float) x));
    }

    /** Give every box that meets or touches the box from {@code from} to {@code to}, in no particular order. */
    void meeting(double[] from, double[] to, IntConsumer each) {
        if (index == null) {
            for (var i = 0; i < low.length; i++) {
                if (meets(i, from, to)) {
                    each.accept(i);
                }
            }
            return;
        }
        var region = new VolumeBounds(floor(0, from[0]), floor(1, from[1]), floor(2, from[2]),
                                      ceiling(0, to[0]), ceiling(1, to[1]), ceiling(2, to[2]));
        index.visitEntitiesIn(region, (id, i) -> {
            if (meets(i, from, to)) {
                each.accept(i);
            }
            return true;
        });
    }

    private float floor(int axis, double x) {
        return (float) Math.max(0, Math.min(2 * SPAN, into(axis, x) - 1));
    }

    private float ceiling(int axis, double x) {
        return (float) Math.max(0, Math.min(2 * SPAN, into(axis, x) + 1));
    }

    private boolean meets(int i, double[] from, double[] to) {
        for (var k = 0; k < 3; k++) {
            if (low[i][k] > to[k] || high[i][k] < from[k]) {
                return false;
            }
        }
        return true;
    }

    /**
     * The box whose content is nearest to p, by {@code distance}, which must be no less than the distance to the box; -1
     * when there is none within {@code most}.
     */
    int nearest(double[] p, double most, IntToDoubleFunction distance) {
        if (index == null) {
            var found = -1;
            var best = most;
            for (var i = 0; i < low.length; i++) {
                var d = distance.applyAsDouble(i);
                if (d <= best && (found < 0 || d < best)) {
                    best = d;
                    found = i;
                }
            }
            return found;
        }
        var query = new Point3f(finite(into(0, p[0])), finite(into(1, p[1])), finite(into(2, p[2])));
        return index.nearestEntity(query, most * scale, (id, i) -> distance.applyAsDouble(i) * scale)
                    .map(n -> n.content())
                    .orElse(-1);
    }

    private static float finite(double x) {
        return (float) Math.max(-1e30, Math.min(1e30, x));
    }
}
