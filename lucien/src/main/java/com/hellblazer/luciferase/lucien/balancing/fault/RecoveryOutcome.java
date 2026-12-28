/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

/**
 * What a call of {@link FaultHandler#attemptRecovery} came to. Only {@link #SUCCEEDED} and {@link #FAILED} are
 * recoveries that ran: they are counted and reported to {@link FaultHandler#notifyRecoveryComplete}, and the other two
 * are not.
 *
 * @author hal.hildebrand
 */
public enum RecoveryOutcome {
    /** The recovery strategy ran and succeeded. */
    SUCCEEDED,
    /** The recovery strategy ran and failed, or threw. */
    FAILED,
    /** Nothing ran: the strategy declines, or the handler does not know the partition. */
    DECLINED,
    /** Nothing ran because there was nothing to run: the partition is healthy. */
    NOT_RUN
}
