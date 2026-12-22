package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The clamp that keeps a direction component from being zero, in each kernel and shader, is the clamp of the CPU reader it
 * is checked against (Luciferase-r8jrw). Two things differed: the DAG and ESVT kernels and {@code raycast_esvt.comp}
 * replaced a component under their epsilon by the epsilon with the sign dropped (so a tiny negative component became
 * positive), and the epsilons were not the readers' (1e-9, 1e-7 against 2^-23 and 2^-21). And a ray along the middle plane
 * of the cube, one component 0 with its origin on a face of a child cell, missed in the ESVO kernel: {@code 0 * infinity}
 * is NaN, and {@code min}/{@code max} drop a NaN, so the ray went into neither of the two cells that share the plane.
 *
 * <p>This is a text pin, and it shows three things only: each reader's rule (by running the reader), that each source holds
 * that epsilon and that sign rule in code (comments are stripped before matching), and that the clamp comes before the first
 * reciprocal of the direction (in the same function for the ESVO and DAG kernels; before the call into the cube test that
 * takes the reciprocal, for the ESVT kernel and shader). It does not show that the compiled kernel computes it: a driver may
 * compile the statement differently, and the statement may be right and still be passed the wrong ray. What shows that is a
 * device: {@code ESVOAlgorithmValidationTest.theKernelHitsWhatTheReaderHitsFromTheEdgeCaseEyes} (the ESVO kernel, axis eyes
 * with zero components), {@code DAGOpenCLRendererBuilderTreeTest} and {@code ESVTGPUCPUParityTest} (OpenCL, {@code RUN_GPU_TESTS=true}),
 * and {@code ESVTGPUIntegrationTest} on the GL shader (Mesa job). CI has no OpenCL device, which is why this pin exists.
 */
class KernelDirectionClampPinTest {

    private static String esvo, dag, esvt, esvtComp;

    /** The source with its comments removed, so that a comment that quotes the statement cannot satisfy a match. */
    private static String code(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", "");
    }

    @BeforeAll
    static void load() {
        ShaderResourceLoader.clearCache();
        esvo = code(ShaderResourceLoader.loadShader("kernels/esvo_ray_traversal.cl"));
        dag = code(ShaderResourceLoader.loadShader("kernels/dag_ray_traversal.cl"));
        esvt = code(ShaderResourceLoader.loadShader("kernels/esvt_ray_traversal.cl"));
        esvtComp = code(ShaderResourceLoader.loadShader("shaders/raycast_esvt.comp"));
    }

    /** What ESVORay.prepareForTraversal does to a component: {x of +0.0, x of -0.0, x of a tiny negative}. */
    private static float[] esvoRule() {
        float[] out = new float[3];
        int i = 0;
        for (float d : new float[] { 0.0f, -0.0f, -1e-12f }) {
            var ray = new ESVORay(0, 0, 0, d, 1, 1);
            ray.prepareForTraversal();
            out[i++] = ray.directionX;
        }
        return out;
    }

    private static float[] esvtRule() {
        float[] out = new float[3];
        int i = 0;
        for (float d : new float[] { 0.0f, -0.0f, -1e-12f }) {
            var ray = new ESVTRay(0, 0, 0, d, 1, 1);
            ray.prepareForTraversal();
            out[i++] = ray.directionX;
        }
        return out;
    }

    private static float literal(String source, String name) {
        var m = java.util.regex.Pattern.compile(name + "\\s*=?\\s*([0-9.]+e-?[0-9]+)f?").matcher(source);
        assertTrue(m.find(), name + " is not defined in the source");
        return Float.parseFloat(m.group(1));
    }

    @Test
    void theReadersRulesAreWhatTheKernelsAreHeldTo() {
        var e = esvoRule();
        var t = esvtRule();
        assertEquals((float) Math.pow(2, -23), e[0], "ESVORay: a zero becomes +2^-23");
        assertEquals((float) Math.pow(2, -23), e[1], "ESVORay: -0.0 is not less than 0, so it becomes +2^-23");
        assertEquals(-(float) Math.pow(2, -23), e[2], "ESVORay: a tiny negative keeps its sign");
        assertEquals((float) Math.pow(2, -21), t[0], "ESVTRay: a zero becomes +2^-21");
        assertEquals(-(float) Math.pow(2, -21), t[1], "ESVTRay: copySign keeps the sign of -0.0");
        assertEquals(-(float) Math.pow(2, -21), t[2], "ESVTRay: a tiny negative keeps its sign");
    }

    @Test
    void theEsvoKernelClampsAsEsvoRayDoes() {
        assertEquals(esvoRule()[0], literal(esvo, "EPS_DIR"), "the epsilon of esvo_ray_traversal.cl is ESVORay's");
        for (var axis : new String[] { "x", "y", "z" }) {
            assertTrue(esvo.contains("dir." + axis + " = fabs(dir." + axis + ") < EPS_DIR ? (dir." + axis + " < 0.0f ? -EPS_DIR : EPS_DIR) : dir." + axis + ";"),
                       "the " + axis + " component keeps its sign (and a zero gives +EPS_DIR, as ESVORay)");
        }
    }

    @Test
    void theDagKernelClampsAsEsvoRayDoes() {
        assertEquals(esvoRule()[0], literal(dag, "EPS_DIR"), "the epsilon of dag_ray_traversal.cl is ESVORay's (it was 1e-9)");
        for (var axis : new String[] { "x", "y", "z" }) {
            assertTrue(dag.contains("dir." + axis + " = fabs(dir." + axis + ") < EPS_DIR ? (dir." + axis + " < 0.0f ? -EPS_DIR : EPS_DIR) : dir." + axis + ";"),
                       "the " + axis + " component keeps its sign");
        }
        assertTrue(!dag.contains("(float3)(1e-9f)"), "the 1e-9 clamp that dropped the sign is gone");
    }

    @Test
    void theEsvtKernelAndShaderClampAsEsvtRayDoes() {
        float eps = esvtRule()[0];
        assertEquals(eps, literal(esvt, "DIR_EPSILON"), "the epsilon of esvt_ray_traversal.cl is ESVTRay's (it was 1e-7)");
        assertEquals(eps, literal(esvtComp, "DIR_EPSILON"), "the epsilon of raycast_esvt.comp is ESVTRay's (it was 1e-7)");
        for (var axis : new String[] { "x", "y", "z" }) {
            assertTrue(esvt.contains("if (abs" + axis.toUpperCase() + " < DIR_EPSILON) rayDir." + axis + " = (as_int(rayDir." + axis
                                     + ") < 0) ? -DIR_EPSILON : DIR_EPSILON;"), "esvt_ray_traversal.cl, " + axis + ": the sign bit decides, as copySign");
            assertTrue(esvtComp.contains("if (abs(ray.direction." + axis + ") < DIR_EPSILON) ray.direction." + axis + " = (floatBitsToInt(ray.direction." + axis
                                         + ") < 0) ? -DIR_EPSILON : DIR_EPSILON;"), "raycast_esvt.comp, " + axis + ": the sign bit decides, as copySign");
        }
        assertTrue(!esvt.contains("rayDir.x = EPSILON;") && !esvtComp.contains("ray.direction.x = EPSILON;"), "the clamp that dropped the sign is gone");
    }

    private static int indexOf(String source, String what) {
        int at = source.indexOf(what);
        assertTrue(at >= 0, "not in the code (comments removed): " + what);
        return at;
    }

    @Test
    void theClampComesBeforeTheFirstReciprocalOfTheDirection() {
        // ESVO and DAG: the clamp and the reciprocal are in one function, a few lines apart
        int esvoClamp = indexOf(esvo, "dir.x = fabs(dir.x) < EPS_DIR");
        int esvoReciprocal = indexOf(esvo, "1.0f / dir;");
        assertTrue(esvoClamp < esvoReciprocal && esvoReciprocal - esvoClamp < 600, "esvo: clamp " + esvoClamp + ", reciprocal " + esvoReciprocal);
        int dagClamp = indexOf(dag, "dir.x = fabs(dir.x) < EPS_DIR");
        int dagReciprocal = indexOf(dag, "1.0f / dir;");
        assertTrue(dagClamp < dagReciprocal && dagReciprocal - dagClamp < 600, "dag: clamp " + dagClamp + ", reciprocal " + dagReciprocal);

        // ESVT: the reciprocal is in the cube test, which the entry point calls after the clamp, and nowhere before it
        indexOf(esvt, "1.0f / rayDir.x");
        int kernelClamp = indexOf(esvt, "rayDir.x = (as_int(rayDir.x) < 0)");
        int kernelCall = indexOf(esvt, "intersectUnitCubeInplace(rayOrigin, rayDir,");
        assertTrue(kernelClamp < kernelCall && kernelCall - kernelClamp < 2000, "esvt kernel: clamp " + kernelClamp + ", call " + kernelCall);
        indexOf(esvtComp, "1.0 / rayDir;");
        int shaderClamp = indexOf(esvtComp, "ray.direction.x = (floatBitsToInt(ray.direction.x) < 0)");
        int shaderCall = indexOf(esvtComp, "intersectUnitCube(ray.origin, ray.direction)");
        assertTrue(shaderClamp < shaderCall && shaderCall - shaderClamp < 2000, "esvt shader: clamp " + shaderClamp + ", call " + shaderCall);
    }

    @Test
    void aCommentThatQuotesTheClampIsNotTheClamp() {
        assertEquals("a   b", code("a /* x */ b"));
        assertEquals("a \nb", code("a // dir.x = fabs(dir.x) < EPS_DIR\nb"));
    }
}
