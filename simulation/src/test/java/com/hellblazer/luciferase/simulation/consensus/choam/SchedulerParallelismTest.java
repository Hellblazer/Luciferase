/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import jdk.management.VirtualThreadSchedulerMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workaround for Delos-yuou (Delos 0.5.2): several members in one JVM with few processors, all running genesis at
 * once, can deadlock in Liquibase, and the group then never becomes active. The JVM that runs a cluster needs more
 * virtual thread carriers than the cluster has members, which the fork argument in {@code simulation/pom.xml} gives.
 * These tests go when the argument does, once Delos releases the fix.
 *
 * @author hal.hildebrand
 */
class SchedulerParallelismTest {

    private static final String PARALLELISM = "jdk.virtualThreadScheduler.parallelism";
    private static final int    NEEDED      = ChoamCluster.LARGEST_CLUSTER + 1;

    @Test
    void thisJvmHasMoreCarriersThanTheLargestClusterHasMembers() {
        var set = System.getProperty(PARALLELISM);
        assertNotNull(set, "-D" + PARALLELISM + " is not set; see test.argLine.extra in simulation/pom.xml");
        assertTrue(Integer.parseInt(set) >= NEEDED, PARALLELISM + "=" + set + ", needed: " + NEEDED);
        // the scheduler reads the property once, when it is made: ask what it took
        var scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
        assertTrue(scheduler.getParallelism() >= NEEDED,
                   "the scheduler has " + scheduler.getParallelism() + " carriers, needed: " + NEEDED);
    }

    @Test
    void aClusterWithMoreMembersThanThatIsRefused(@WorkDirectory Path dir) {
        var builder = ChoamCluster.builder(dir).members(ChoamCluster.LARGEST_CLUSTER + 1);
        assertThrows(IllegalArgumentException.class, () -> builder.build().close());
    }
}
