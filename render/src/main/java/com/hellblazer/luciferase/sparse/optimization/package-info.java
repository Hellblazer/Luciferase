/**
 * Generic optimization framework for sparse voxel data structures.
 *
 * <p>This package provides the optimization infrastructure. It is generic over the
 * data type; the ESVT (tetrahedral) optimizers and pipeline are its implementers:
 *
 * <ul>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.AbstractOptimizationPipeline} -
 *       Base class for optimization pipelines</li>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.Optimizer} -
 *       Interface for individual optimizers</li>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.OptimizationResult} -
 *       Result of running the optimization pipeline</li>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.OptimizationReport} -
 *       Detailed report of optimization steps</li>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.OptimizationStep} -
 *       Single optimization step result</li>
 *   <li>{@link com.hellblazer.luciferase.sparse.optimization.OptimizerStats} -
 *       Per-optimizer statistics tracking</li>
 * </ul>
 *
 * <p><b>Architecture:</b> A pipeline extends
 * {@link com.hellblazer.luciferase.sparse.optimization.AbstractOptimizationPipeline},
 * which holds the pipeline logic. Type-specific optimizer execution is handled in the
 * subclass. The ESVT pipeline is the one subclass.
 *
 * @author hal.hildebrand
 */
package com.hellblazer.luciferase.sparse.optimization;
