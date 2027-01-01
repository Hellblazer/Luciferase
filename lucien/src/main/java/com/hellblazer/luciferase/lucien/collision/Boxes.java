// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.BoxTree;

import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.IntToDoubleFunction;

/**
 * A fixed set of axis-aligned boxes, searched through lucien's {@link BoxTree}, in the coordinates they have: nothing is
 * moved or scaled, and a box very far off costs the others nothing. What a search gives is every box it must and no
 * other. A handful of boxes is gone through one by one, with no tree built.
 * <p>
 * The tree holds floats, and the boxes and the searches are cast to them as they are, not rounded outwards: a cast to
 * float keeps the order of numbers, so boxes that meet as doubles meet as floats, and {@link #meets} then tells exactly.
 * In {@link #nearest} a box may come out farther than its content by half the last place of a float, well inside the
 * margin the tree allows for that.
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
                float from = (float) low[i][k], to = (float) high[i][k];
                // a box with nothing in it has its corners crossed: the tree takes none such, and meets() passes it by
                corners[6 * i + k] = Math.min(from, to);
                corners[6 * i + 3 + k] = Math.max(from, to);
            }
        }
        tree = BoxTree.of(corners);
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
        tree.visit((float) from[0], (float) from[1], (float) from[2], (float) to[0], (float) to[1], (float) to[2], i -> {
            if (meets(i, from, to)) {
                each.accept(i);
            }
            return true;
        });
    }

    /**
     * Whether some box that meets or touches the box from {@code from} to {@code to} passes {@code test}. No box is tried
     * after the first that does.
     */
    boolean any(double[] from, double[] to, IntPredicate test) {
        if (tree == null) {
            for (var i = 0; i < low.length; i++) {
                if (meets(i, from, to) && test.test(i)) {
                    return true;
                }
            }
            return false;
        }
        return !tree.visit((float) from[0], (float) from[1], (float) from[2], (float) to[0], (float) to[1],
                           (float) to[2], i -> !(meets(i, from, to) && test.test(i)));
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
