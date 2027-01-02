/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/** What one node sends another beside the log ({@link OwnershipCodec#encodeMessage}). It decides nothing by itself. */
public sealed interface NodeMessage permits HandoverState, Backup, BackupKept, BackupAsk, BackupAnswer,
                                             RegionGiven, RegionAsk, Handovers, Summaries,
                                             Reports {
}
