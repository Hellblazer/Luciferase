// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.BoxTree;

import java.util.function.IntConsumer;
import java.util.function.IntToDoubleFunction;

/**
 * A fixed set of axis-aligned boxes, searched through lucien's {@link BoxTree}. The tree holds floats, so each box is
 * put in it rounded outwards and in the coordinates it has: nothing is moved or scaled, and a box very far off costs the
 * others nothing. What a search gives is every box it must and no other. A handful of boxes is gone through one by one,
 * with no tree built.
 */
final class Boxes {

    private static final int FEW = 32;

    private final double[][] low;
    private final double[][] high;
    private final BoxTree    tree;

    Boxes(double[][] low, double[][] high) {
        this.low = low;
        this.high = high;
        if (low.length <= FEW) {
            tree = null;
            return;
        }
        var corners = new float[6 * low.length];
        for (var i = 0; i < low.length; i++) {
            for (var k = 0; k < 3; k++) {
                float from = down(low[i][k]), to = up(high[i][k]);
                // a box with nothing in it has its corners crossed: the tree takes none such, and meets() passes it by
                corners[6 * i + k] = Math.min(from, to);
                corners[6 * i + 3 + k] = Math.max(from, to);
            }
        }
        tree = BoxTree.of(corners);
    }

    /** A float no greater than x. */
    private static float down(double x) {
        return Math.nextDown((float) x);
    }

    /** A float no less than x. */
    private static float up(double x) {
        return Math.nextUp((float) x);
    }

    /** Give every box that meets or touches the box from {@code from} to {@code to}, in no particular order. */
    void meeting(double[] from, double[] to, IntConsumer each) {
        if (tree == null) {
            for (var i = 0; i < low.length; i++) {
                if (meets(i, from, to)) {
                    each.accept(i);
                }
            }
            return;
        }
        tree.visit(down(from[0]), down(from[1]), down(from[2]), up(to[0]), up(to[1]), up(to[2]), i -> {
            if (meets(i, from, to)) {
                each.accept(i);
            }
            return true;
        });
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
        if (tree == null) {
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
        return tree.nearest(finite(p[0]), finite(p[1]), finite(p[2]), most, distance);
    }

    private static float finite(double x) {
        return (float) Math.max(-Float.MAX_VALUE, Math.min(Float.MAX_VALUE, x));
    }
}
