package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The clamp that keeps a direction component from being zero, in the ESVO and DAG kernels, is the clamp of the CPU reader
 * each is checked against (Luciferase-r8jrw). The ESVT kernel and {@code raycast_esvt.comp} have no clamp, as
 * {@code ESVTTraversal} has none: their cube test takes a zero component exactly. Two things differed: the DAG and ESVT kernels and {@code raycast_esvt.comp}
 * replaced a component under their epsilon by the epsilon with the sign dropped (so a tiny negative component became
 * positive), and the epsilons were not the readers' (1e-9, 1e-7 against 2^-23 and 2^-21). And a ray along the middle plane
 * of the cube, one component 0 with its origin on a face of a child cell, missed in the ESVO kernel: {@code 0 * infinity}
 * is NaN, and {@code min}/{@code max} drop a NaN, so the ray went into neither of the two cells that share the plane.
 *
 * <p>This is a text pin, and it shows three things only: each reader's rule (by running the reader), that each source holds
 * that epsilon and that sign rule in code (comments are stripped before matching), and that the clamp comes before the first
 * reciprocal of the direction (in the same function for the ESVO and DAG kernels). For the ESVT kernel and shader it shows
 * that there is no clamp and that the parallel case is taken before the one reciprocal. It does not show that the compiled kernel computes it: a driver may
 * compile the statement differently, and the statement may be right and still be passed the wrong ray. What shows that is a
 * device: {@code ESVOAlgorithmValidationTest.theKernelHitsWhatTheReaderHitsFromTheEdgeCaseEyes} (the ESVO kernel, axis eyes
 * with zero components), {@code DAGOpenCLRendererBuilderTreeTest} and {@code InspectionParityDeviceTest} (OpenCL, {@code RUN_GPU_TESTS=true}),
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
    void theEsvtKernelAndShaderDoNotClamp() {
        for (var source : new String[] { esvt, esvtComp }) {
            assertTrue(!source.contains("DIR_EPSILON"), "a clamp of the direction");
            assertTrue(!java.util.regex.Pattern.compile("(rayDir|ray\\.direction)\\.[xyz]\\s*=[^=]").matcher(source).find(),
                       "a direction component is rewritten");
            var squashed = source.replaceAll("\\s+", " ");
            for (var axis : new String[] { "x", "y", "z" }) {
                assertTrue(squashed.contains("slab(rayOrigin." + axis + ", rayDir." + axis + ","),
                           "the cube test of axis " + axis);
            }
        }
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

        // ESVT: no clamp; the one reciprocal of a direction component is in slab, after the parallel case has returned
        assertParallelBeforeReciprocal(esvt, "1.0f / dir;", "1.0f / rayDir");
        assertParallelBeforeReciprocal(esvtComp, "1.0 / dir;", "1.0 / rayDir");
    }

    private static void assertParallelBeforeReciprocal(String source, String reciprocal, String another) {
        int parallel = indexOf(source, "if (dir < SMALLEST_NORMAL && dir > -SMALLEST_NORMAL) {");
        int divided = indexOf(source, reciprocal);
        assertTrue(parallel < divided && divided - parallel < 600, "parallel " + parallel + ", reciprocal " + divided);
        assertTrue(!source.contains(another), "a reciprocal outside slab: " + another);
    }

    @Test
    void aCommentThatQuotesTheClampIsNotTheClamp() {
        assertEquals("a   b", code("a /* x */ b"));
        assertEquals("a \nb", code("a // dir.x = fabs(dir.x) < EPS_DIR\nb"));
    }
}
