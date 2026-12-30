/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.gpu;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The one renderer of a render bridge: made, started and closed on the bridge's render thread. At most one is under way
 * or alive at a time, and one that does not start is closed.
 */
public final class BridgeRenderer<R extends AutoCloseable> {

    private static final Logger log = LoggerFactory.getLogger(BridgeRenderer.class);

    private final Executor    renderThread;
    private final Supplier<R> make;
    private final Consumer<R> start;

    private          CompletableFuture<Void> initialization; // guarded by this
    private          boolean                 closed;         // guarded by this
    private volatile R                       renderer;       // set on the render thread once started

    /**
     * @param renderThread runs tasks one at a time, in the order given
     * @param make         makes a renderer
     * @param start        starts it; a renderer whose start throws is closed
     */
    public BridgeRenderer(Executor renderThread, Supplier<R> make, Consumer<R> start) {
        this.renderThread = renderThread;
        this.make = make;
        this.start = start;
    }

    /**
     * Make and start the renderer. A call while that is under way, or after it has succeeded, makes no other renderer. A
     * call after a failed one tries again with a new renderer.
     *
     * @return completes when the renderer has started, exceptionally when it did not or the bridge is closed
     */
    public synchronized CompletableFuture<Void> initialize() {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("The render bridge is closed"));
        }
        if (initialization == null || initialization.isCompletedExceptionally()) {
            initialization = CompletableFuture.runAsync(this::makeAndStart, renderThread);
        }
        return initialization.copy(); // a caller that cancels its future does not make this one look failed
    }

    /** The started renderer; null before it has started and after {@link #close()} has run. */
    public R get() {
        return renderer;
    }

    public boolean isReady() {
        return renderer != null;
    }

    /** Close the renderer on the render thread, after any initialization under way. */
    public synchronized void close() {
        if (!closed) {
            closed = true;
            renderThread.execute(this::release);
        }
    }

    private void makeAndStart() {
        R candidate;
        try {
            candidate = make.get();
        } catch (RuntimeException | Error e) {
            // start reports its own failures; a renderer that was never made has no one else to report it
            log.error("Failed to create the renderer", e);
            throw e;
        }
        var started = false;
        try {
            start.accept(candidate);
            renderer = candidate;
            started = true;
        } finally {
            if (!started) {
                closeQuietly(candidate);
            }
        }
    }

    private void release() {
        var current = renderer;
        renderer = null;
        if (current != null) {
            closeQuietly(current);
        }
    }

    private static void closeQuietly(AutoCloseable candidate) {
        try {
            candidate.close();
        } catch (Exception e) {
            log.error("Error closing a renderer", e);
        }
    }
}
