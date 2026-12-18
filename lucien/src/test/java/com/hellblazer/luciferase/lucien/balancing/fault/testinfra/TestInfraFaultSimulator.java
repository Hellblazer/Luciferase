package com.hellblazer.luciferase.lucien.balancing.fault.testinfra;

import com.hellblazer.luciferase.common.time.TestClock;

/**
 * @deprecated Use {@link FaultInjector} instead.
 * <p>
 * This class has been renamed to avoid conflict with the existing
 * DetectorFaultSimulator in the parent package.
 */
@Deprecated(since = "P5.1", forRemoval = true)
public class TestInfraFaultSimulator extends FaultInjector {
    /**
     * @deprecated Use {@link FaultInjector} constructor instead.
     */
    @Deprecated(since = "P5.1", forRemoval = true)
    public TestInfraFaultSimulator(TestClock clock) {
        super(clock);
    }
}
