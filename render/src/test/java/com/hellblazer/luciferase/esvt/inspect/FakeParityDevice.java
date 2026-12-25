// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.core.ESVTData;

import java.util.function.Consumer;

/** A device that answers with the CPU reader's own hits, after {@code change} has had its way with them. */
public final class FakeParityDevice implements ParityDevice {

    private final Consumer<Cast> change;

    public FakeParityDevice(Consumer<Cast> change) {
        this.change = change;
    }

    public static FakeParityDevice agreeing() {
        return new FakeParityDevice(cast -> { });
    }

    @Override
    public Cast cast(ESVTData data, float[] rays) {
        int count = rays.length / 6;
        var cast = new Cast("fake", new boolean[count], new float[count], new float[3 * count], new float[3 * count]);
        var cpu = new CpuCaster(data);
        for (int i = 0; i < count; i++) {
            var hit = cpu.cast(rays, i);
            cast.hit()[i] = hit.hit();
            if (hit.hit()) {
                cast.distance()[i] = hit.distance();
                for (int axis = 0; axis < 3; axis++) {
                    cast.points()[3 * i + axis] = hit.point().get(axis);
                    // a hit without a contour normal has the kernel's face normal, which is not compared
                    cast.normals()[3 * i + axis] = hit.normal() == null ? 0f : hit.normal().get(axis);
                }
            }
        }
        change.accept(cast);
        return cast;
    }
}
