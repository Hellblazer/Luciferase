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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Executes Phase 2 (Ghost Exchange) of the parallel balancing algorithm.
 *
 * <p>This phase asks {@link DistributedGhostManager} to synchronize with every known rank, waiting no longer than
 * {@link BalanceConfiguration#timeoutPerRound()}; the result says which ranks the exchange did not reach. The manager
 * sends the ghosts of its own boundary detector. The phase collects none: {@link GhostExchangeResult#receivedGhosts()}
 * is always empty and {@link #applyReceivedGhosts} only logs what it is given.
 *
 * @param <Key> the spatial key type
 * @param <ID> the entity ID type
 * @param <Content> the content type
 * @author hal.hildebrand
 */
public class GhostExchangePhase<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(GhostExchangePhase.class);

    private final BalanceConfiguration configuration;

    /**
     * Create a new ghost exchange phase executor.
     *
     * @param configuration the balance configuration
     */
    public GhostExchangePhase(BalanceConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "Configuration cannot be null");
    }

    /**
     * Exchange ghost elements with neighboring partitions.
     *
     * <p>Synchronizes through {@code ghostManager}, which sends the boundary ghosts it finds itself.
     *
     * @param localGhosts counted and logged; they are not what the manager sends
     * @param ghostManager the distributed ghost manager for communication
     * @return the result of the exchange operation
     */
    public GhostExchangeResult<Key, ID, Content> exchange(List<GhostElement<Key, ID, Content>> localGhosts,
                                       DistributedGhostManager<Key, ID, Content> ghostManager) {
        Objects.requireNonNull(localGhosts, "Local ghosts cannot be null");
        Objects.requireNonNull(ghostManager, "Ghost manager cannot be null");

        log.debug("Exchanging {} boundary ghosts with neighbors", localGhosts.size());

        try {
            // Perform synchronization with all processes, no longer than a round may take
            var sync = ghostManager.synchronizeWithAllProcesses(configuration.timeoutPerRound());

            // The manager hands none back
            List<GhostElement<Key, ID, Content>> receivedGhosts = new ArrayList<>();

            // Verify level information is present
            for (var ghost : localGhosts) {
                var level = ghost.getSpatialKey().getLevel();
                log.trace("Sending ghost at level {}: {}", level, ghost);
            }

            log.debug("Ghost exchange completed: sent {}, received {}",
                     localGhosts.size(), receivedGhosts.size());

            return new GhostExchangeResult<>(localGhosts.size(), receivedGhosts, sync);

        } catch (Exception e) {
            log.error("Ghost exchange failed", e);
            return new GhostExchangeResult<>(0, new ArrayList<>(),
                                             new DistributedGhostManager.SyncOutcome(List.of(), List.of(), false,
                                                                                     String.valueOf(e.getMessage())));
        }
    }

    /**
     * Apply received ghost elements to the local ghost layer.
     *
     * <p>Logs them. It adds nothing to a ghost layer.
     *
     * @param receivedGhosts the ghost elements received from neighbors
     */
    public void applyReceivedGhosts(List<GhostElement<Key, ID, Content>> receivedGhosts) {
        Objects.requireNonNull(receivedGhosts, "Received ghosts cannot be null");

        log.debug("Applying {} received ghosts", receivedGhosts.size());

        for (var ghost : receivedGhosts) {
            var level = ghost.getSpatialKey().getLevel();
            log.trace("Applying ghost at level {}: {}", level, ghost);
        }
    }

    /**
     * Result of a ghost exchange operation.
     *
     * @param ghostsSent the number of ghosts sent to neighbors
     * @param receivedGhosts the ghost elements received from neighbors
     * @param sync what became of the synchronization with them
     * @param <K> the spatial key type
     * @param <I> the entity ID type
     * @param <C> the content type
     */
    public record GhostExchangeResult<K extends SpatialKey<K>, I extends EntityID, C>(
        int ghostsSent,
        List<GhostElement<K, I, C>> receivedGhosts,
        DistributedGhostManager.SyncOutcome sync
    ) {
        /**
         * Check if any ghosts were exchanged.
         */
        public boolean hasExchange() {
            return ghostsSent > 0 || !receivedGhosts.isEmpty();
        }

        /**
         * Get the number of ghosts received.
         */
        public int ghostsReceived() {
            return receivedGhosts.size();
        }
    }
}
