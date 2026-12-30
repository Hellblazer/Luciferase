package com.hellblazer.luciferase.sparse.gpu;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLContext;
import com.hellblazer.luciferase.resource.compute.opencl.ScriptedOpenCLContext;
import com.hellblazer.luciferase.sparse.core.SparseVoxelData;
import com.hellblazer.luciferase.sparse.core.SparseVoxelNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A renderer releases the shared {@link OpenCLContext} only for a reference its own {@code acquire()} took, and once.
 * The context is gpu-support's, over a scripted driver: no device and no native library. Compiling and allocating are
 * replaced, so nothing here calls OpenCL.
 */
class AbstractOpenCLRendererContextTest {

    private final AtomicBoolean       hasDevice = new AtomicBoolean(true);
    private final OpenCLContext       context   = ScriptedOpenCLContext.create(hasDevice);
    private final ListAppender<ILoggingEvent> contextLog = new ListAppender<>();

    @BeforeEach
    void captureContextLog() {
        contextLog.start();
        ((Logger) LoggerFactory.getLogger(OpenCLContext.class)).addAppender(contextLog);
    }

    @AfterEach
    void stopCapturing() {
        ((Logger) LoggerFactory.getLogger(OpenCLContext.class)).detachAppender(contextLog);
    }

    @Test
    void aFailedAcquireReleasesNothing() {
        hasDevice.set(false);
        var renderer = new ContextOnlyRenderer(context);

        assertThrows(RuntimeException.class, renderer::initialize);

        assertEquals(0, context.getRefCount());
        assertEquals(0, warnings(), "release() after a failed acquire() warns: " + contextLog.list);
    }

    @Test
    void aFailedAcquireLeavesAnotherUsersReference() {
        hasDevice.set(false);
        var renderer = new ContextOnlyRenderer(context);
        // another user of the shared context gets it between this renderer's failed acquire() and its dispose()
        renderer.duringDispose = () -> {
            hasDevice.set(true);
            context.acquire();
        };

        assertThrows(RuntimeException.class, renderer::initialize);

        assertEquals(1, context.getRefCount(), "the other user's reference");
    }

    @Test
    void closingANeverInitializedRendererReleasesNothing() {
        context.acquire(); // another user
        var renderer = new ContextOnlyRenderer(context);

        renderer.close();

        assertEquals(1, context.getRefCount(), "the other user's reference");
    }

    @Test
    void initializeThenCloseTwiceReleasesItsOneReference() {
        context.acquire(); // another user
        var renderer = new ContextOnlyRenderer(context);

        renderer.initialize();
        assertEquals(2, context.getRefCount());

        renderer.close();
        assertEquals(1, context.getRefCount(), "close() releases the renderer's reference");

        renderer.close();
        assertEquals(1, context.getRefCount(), "a second close() releases nothing");
        assertEquals(0, warnings());
    }

    @Test
    void aFailureAfterAcquireReleasesTheReference() {
        context.acquire(); // another user
        var renderer = new ContextOnlyRenderer(context);
        renderer.failCompile = true;

        assertThrows(RuntimeException.class, renderer::initialize);

        assertEquals(1, context.getRefCount(), "the renderer's reference is released, the other user's is not");
    }

    @Test
    void initializeAfterCloseIsRefused() {
        var renderer = new ContextOnlyRenderer(context);
        renderer.initialize();
        renderer.close();

        assertThrows(IllegalStateException.class, renderer::initialize);

        assertEquals(0, context.getRefCount(), "nothing is acquired that close() can no longer release");
        assertFalse(renderer.isInitialized());
    }

    @Test
    void initializeAfterAFailedInitializeIsRefused() {
        var renderer = new ContextOnlyRenderer(context);
        renderer.failCompile = true;
        assertThrows(RuntimeException.class, renderer::initialize);
        renderer.failCompile = false; // the cause has passed; the renderer is disposed all the same

        assertThrows(IllegalStateException.class, renderer::initialize);

        assertEquals(0, context.getRefCount(), "nothing is acquired that close() can no longer release");
        assertFalse(renderer.isInitialized());
    }

    /** An {@code Error} (an allocation that runs out of memory, an assertion) is a failed initialisation too. */
    @Test
    void anErrorDuringInitializeDisposesTheRenderer() {
        context.acquire(); // another user
        var renderer = new ContextOnlyRenderer(context);
        renderer.compileError = new AssertionError("out of memory (scripted)");

        var thrown = assertThrows(AssertionError.class, renderer::initialize);

        assertSame(renderer.compileError, thrown, "the Error reaches the caller as it is");
        assertTrue(renderer.isDisposed());
        assertEquals(1, context.getRefCount(), "the renderer's reference is released, the other user's is not");
        renderer.compileError = null;
        assertThrows(IllegalStateException.class, renderer::initialize);
        assertEquals(1, context.getRefCount());
    }

    private long warnings() {
        return contextLog.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    }

    /** The base class's lifecycle with nothing behind it but the context. */
    private static final class ContextOnlyRenderer
    extends AbstractOpenCLRenderer<SparseVoxelNode, SparseVoxelData<SparseVoxelNode>> {

        boolean  failCompile;
        Error    compileError;
        Runnable duringDispose = () -> {
        };

        ContextOnlyRenderer(OpenCLContext context) {
            super(4, 4, context);
        }

        @Override
        void compileKernel() {
            if (compileError != null) {
                throw compileError;
            }
            if (failCompile) {
                throw new IllegalStateException("kernel does not build (scripted)");
            }
        }

        @Override
        void allocateCommonBuffers() {
        }

        @Override
        protected void disposeTypeSpecificBuffers() {
            duringDispose.run();
        }

        @Override
        protected String getRendererName() {
            return "ContextOnlyRenderer";
        }

        @Override
        protected String getKernelSource() {
            return "";
        }

        @Override
        protected String getKernelEntryPoint() {
            return "none";
        }

        @Override
        protected boolean hasDataUploaded() {
            return false;
        }

        @Override
        protected void allocateTypeSpecificBuffers() {
        }

        @Override
        protected void uploadDataBuffers(SparseVoxelData<SparseVoxelNode> data) {
        }

        @Override
        protected void setKernelArguments() {
        }

        @Override
        protected void readTypeSpecificResults() {
        }

        @Override
        protected int computePixelColor(float hitX, float hitY, float hitZ, float distance, float[] extraData) {
            return 0;
        }
    }
}
