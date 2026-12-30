// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import org.slf4j.Logger;

/**
 * A task handed to an executor to run once, whose future nobody reads: a failure is logged at ERROR and thrown on. For
 * a task that repeats use {@link PeriodicTask}.
 */
public final class LoggedTask implements Runnable {

    private final String name;
    private final Logger log;
    private final Runnable body;

    /**
     * @param name what the task is, as the subject of the log line
     * @param log  the owner's logger
     * @param body what the run does
     */
    public LoggedTask(String name, Logger log, Runnable body) {
        this.name = name;
        this.log = log;
        this.body = body;
    }

    @Override
    public void run() {
        try {
            body.run();
        } catch (Throwable e) {
            log.error("{} failed", name, e);
            throw e;
        }
    }
}
