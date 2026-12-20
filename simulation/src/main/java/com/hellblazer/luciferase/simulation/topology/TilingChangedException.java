package com.hellblazer.luciferase.simulation.topology;

/**
 * Tells the executor that a splitter's or merger's own undo could not put back the tiling it changed (the source of a
 * split could not be re-added, or a collapse's child could not be re-added): the bubbles the failed operation added
 * are now the tiling, or part of it, and the executor must not sweep them (Luciferase-fy4fu). Like
 * {@link RecordsLostException} it travels as a suppressed exception on the exception the operation rethrows. The
 * executor reads it with {@link LostRecords#tilingChangedIn(Throwable)} and reports it as
 * {@link TopologyExecutionResult#tilingChanged()}.
 */
final class TilingChangedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    TilingChangedException(String message) {
        super(message, null, false, false);
    }
}
