// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.tetree.Tet;

import javax.vecmath.Point3i;

/**
 * The cell of a pyramid index key, for tests outside this package.
 *
 * @author hal.hildebrand
 */
public final class PyramidCells {

    private PyramidCells() {
    }

    /** The vertices of the key's tetrahedron, or null when the key's cell is a pyramid. */
    public static Point3i[] tetVertices(PyramidKey key) {
        return PyramidIndex.elementFromKey(key) instanceof Tet tet ? tet.coordinates() : null;
    }

    /** The low corner of the cube around a pyramid cell. */
    public static Point3i anchor(PyramidKey key) {
        var pyramid = (Pyramid) PyramidIndex.elementFromKey(key);
        return new Point3i(pyramid.x(), pyramid.y(), pyramid.z());
    }
}
