package com.hellblazer.luciferase.resource.compute.opencl;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A real gpu-support {@link OpenCLContext}, with its reference counting, over a driver that makes no OpenCL call: the
 * handles are fixed numbers and no native library is loaded. It is in gpu-support's package because the driver and the
 * constructor that takes it are package private there. The handles must never reach OpenCL.
 */
public final class ScriptedOpenCLContext {

    private ScriptedOpenCLContext() {
    }

    /**
     * @param hasDevice read by each initialisation: while false, {@link OpenCLContext#acquire()} throws
     */
    public static OpenCLContext create(AtomicBoolean hasDevice) {
        return new OpenCLContext(new OpenCLContext.Driver() {
            @Override
            public long device() {
                if (!hasDevice.get()) {
                    throw new RuntimeException("no device (scripted)");
                }
                return 1L;
            }

            @Override
            public long createContext(long device) {
                return 2L;
            }

            @Override
            public long createQueue(long context, long device, long properties) {
                return 3L;
            }

            @Override
            public void releaseQueue(long queue) {
            }

            @Override
            public void releaseContext(long context) {
            }
        });
    }
}
