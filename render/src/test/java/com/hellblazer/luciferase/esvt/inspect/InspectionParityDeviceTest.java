// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.gpu.ESVTOpenCLRenderer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The OpenCL kernel against the CPU reader on the same seeded rays. Not run in CI (no GPU). */
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
class InspectionParityDeviceTest {

    private static final Logger log = LoggerFactory.getLogger(InspectionParityDeviceTest.class);

    @Test
    void theKernelAnswersTheSeededRaysAsTheCpuReaderDoes() {
        Assumptions.assumeTrue(ESVTOpenCLRenderer.isOpenCLAvailable(), "OpenCL not available");
        var parity = new RayParity(new OpenCLParityDevice());
        var failures = new ArrayList<String>();
        for (var type : new String[] { "spheres", "scatter" }) {
            for (var contoured : new boolean[] { false, true }) {
                var voxels = SeededScene.voxels(type, 11, 32, type.equals("spheres") ? 4 : 2000);
                var builder = contoured ? new ESVTBuilder() : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
                var data = builder.buildFromVoxels(voxels, 5, 32);
                var result = parity.compare(data, InspectionRays.seeded(7, 20_000), "seeded", 5);
                var line = type + (contoured ? " contoured" : " plain") + " on " + result.device() + ": rays "
                           + result.rays() + ", CPU hits " + result.cpuHits() + ", device hits " + result.deviceHits()
                           + ", hit/miss " + result.hitMissMismatches() + ", distance " + result.distanceMismatches()
                           + ", point " + result.pointMismatches() + ", worst distance "
                           + result.worstDistanceDifference() + ", worst point " + result.worstPointDifference();
                log.info("PARITY {}", line);
                for (var mismatch : result.firstMismatches()) {
                    log.info("  ray {} {}: {} CPU {} device {}", mismatch.ray(), mismatch.kind(), mismatch.input(),
                             mismatch.cpu(), mismatch.device());
                }
                assertTrue(result.cpuHits() > 2000, "too few hits to compare: " + line);
                if (result.mismatches() != 0) {
                    failures.add(line);
                }
            }
        }
        // a camera 100 away: the traversal moves each ray toward the cube, and the distance is as large as the camera's
        var far = new float[128 * 128 * 6];
        var eye = new Point3f(58.5f, 52.5f, 70.5f);
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                var ray = InspectionRays.pixel(eye, new Point3f(0.5f, 0.5f, 0.5f), 0.8f, 128, 128, x, y);
                System.arraycopy(ray, 0, far, (y * 128 + x) * 6, 6);
            }
        }
        var data = new ESVTBuilder().buildFromVoxels(SeededScene.voxels("spheres", 11, 32, 4), 5, 32);
        var result = parity.compare(data, far, "camera", 5);
        var line = "far camera on " + result.device() + ": rays " + result.rays() + ", CPU hits " + result.cpuHits()
                   + ", device hits " + result.deviceHits() + ", hit/miss " + result.hitMissMismatches()
                   + ", distance " + result.distanceMismatches() + ", point " + result.pointMismatches()
                   + ", worst distance " + result.worstDistanceDifference() + ", worst point "
                   + result.worstPointDifference();
        log.info("PARITY {}", line);
        for (var mismatch : result.firstMismatches()) {
            log.info("  ray {} {}: {} CPU {} device {}", mismatch.ray(), mismatch.kind(), mismatch.input(),
                     mismatch.cpu(), mismatch.device());
        }
        assertTrue(result.cpuHits() > 1000, "too few hits to compare: " + line);
        if (result.mismatches() != 0) {
            failures.add(line);
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }
}
