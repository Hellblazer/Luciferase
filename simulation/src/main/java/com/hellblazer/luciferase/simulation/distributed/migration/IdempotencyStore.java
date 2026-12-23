/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe idempotency token store with TTL (Time-To-Live).
 * <p>
 * Prevents duplicate migration operations by tracking previously seen tokens.
 * Each token has an expiration time (default 5 minutes) after which it can be
 * cleaned up to prevent unbounded memory growth.
 * <p>
 * Thread-Safety:
 * - Uses ConcurrentHashMap for lock-free token storage
 * - checkAndStore() is atomic using putIfAbsent()
 * - cleanup() can run concurrently with other operations
 * <p>
 * Example usage:
 * <pre>
 * var store = new IdempotencyStore();
 *
 * if (store.checkAndStore(token)) {
 *     // First time seeing this token - execute migration
 *     executeMigration(entity);
 * } else {
 *     // Duplicate token - skip migration
 *     log.debug("Skipping duplicate migration for token {}", token.toUUID());
 * }
 *
 * // Periodic cleanup (e.g., every 60 seconds)
 * store.cleanup();
 * </pre>
 *
 * @author hal.hildebrand
 */
public class IdempotencyStore {

    private static final Logger log                = LoggerFactory.getLogger(IdempotencyStore.class);
    private static final long   DEFAULT_TTL_MS     = 300_000; // 5 minutes
    private static final long   CLEANUP_BATCH_SIZE = 100;

    /**
     * Token entry with expiration timestamp.
     *
     * @param storedAt Timestamp when token was stored (milliseconds)
     * @param owner    For migration keys, the {@link IdempotencyToken#toUUID()} of the token that acquired the
     *                 key (so only it can release it); null for plain token entries
     */
    private record TokenEntry(long storedAt, UUID owner) {
        boolean isExpired(long ttlMs, long currentTime) {
            return (currentTime - storedAt) > ttlMs;
        }
    }

    /**
     * A migration request: its future, and the time its outcome is kept from ({@code -1} until there is one to keep).
     * That is when the outcome was recorded, which the coordinator does before it completes the future. A success that
     * was completed and never recorded gets the time a claim or cleanup first sees it. A success is kept; a failure is
     * kept only if a caller was told the outcome was unknown, until a repeat has read it.
     */
    private static final class RequestEntry {
        final CompletableFuture<MigrationResult> future = new CompletableFuture<>();
        // What callers' futures are taken from while the request runs. The coordinator running it completes it with
        // the outcome, or earlier with "unknown" if it gives up on it, so repeats at any coordinator learn that too
        final CompletableFuture<MigrationResult> answer = new CompletableFuture<>();
        final String entityId;
        final UUID   sourceId;
        final UUID   destId;
        volatile long completedAt = -1L;
        volatile boolean awaited;  // a caller was told the outcome is unknown and will repeat the request to learn it

        RequestEntry(String entityId, UUID sourceId, UUID destId) {
            this.entityId = entityId;
            this.sourceId = sourceId;
            this.destId = destId;
        }

        boolean sameMigration(String entity, UUID source, UUID dest) {
            return entityId.equals(entity) && sourceId.equals(source) && destId.equals(dest);
        }

        boolean succeeded() {
            return future.isDone() && !future.isCompletedExceptionally() && future.join().success();
        }

        /** Whether the finished request is one to keep for the time to live. */
        boolean kept() {
            return succeeded() || (awaited && future.isDone() && !future.isCompletedExceptionally());
        }

        /** The time the outcome is kept from, set now if it was never recorded so that it cannot live forever. */
        long keptFrom(long now) {
            if (completedAt < 0) {
                completedAt = now;
            }
            return completedAt;
        }
    }

    /**
     * The answer to {@link #claimRequest}.
     *
     * @param future the request's future: the caller's to complete when {@code owner}, otherwise the first
     *               request's, to return
     * @param owner  true when the caller is the first to claim the id and must run the migration
     */
    public record RequestClaim(CompletableFuture<MigrationResult> future, boolean owner) {
    }

    /**
     * The coordinator's view of a claim or of a remembered request.
     *
     * @param future the request's future, as in {@link RequestClaim}: done once the outcome is recorded
     * @param answer what callers' futures are taken from while {@code future} is not done
     * @param owner  true when the caller must run the migration
     */
    record Claim(CompletableFuture<MigrationResult> future, CompletableFuture<MigrationResult> answer, boolean owner) {
    }

    /**
     * Statistics record for monitoring store performance.
     *
     * @param tokensStored       Number of unique tokens stored
     * @param duplicatesRejected Number of duplicate token attempts rejected
     * @param tokensExpired      Number of tokens expired and removed
     */
    public record IdempotencyStoreStats(long tokensStored, long duplicatesRejected, long tokensExpired) {
    }

    // Token storage: UUID -> TokenEntry
    private final ConcurrentHashMap<UUID, TokenEntry> tokens;

    // Migration requests by the caller's request id (Luciferase-x42ck)
    private final ConcurrentHashMap<UUID, RequestEntry> requests = new ConcurrentHashMap<>();

    // TTL in milliseconds
    private final long ttlMs;

    // Metrics
    private final AtomicLong tokensStored;
    private final AtomicLong duplicatesRejected;
    private final AtomicLong tokensExpired;
    private volatile Clock clock = Clock.system();

    /**
     * Create store with default TTL (5 minutes).
     */
    public IdempotencyStore() {
        this(DEFAULT_TTL_MS);
    }

    /**
     * Create store with custom TTL.
     *
     * @param ttlMs Time-to-live in milliseconds
     */
    public IdempotencyStore(long ttlMs) {
        this.tokens = new ConcurrentHashMap<>();
        this.ttlMs = ttlMs;
        this.tokensStored = new AtomicLong(0);
        this.duplicatesRejected = new AtomicLong(0);
        this.tokensExpired = new AtomicLong(0);
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Check if token is duplicate and store if new.
     * <p>
     * This is an atomic operation - only the first caller for a given token
     * will return true. All subsequent callers (duplicates) will return false.
     * <p>
     * Thread-safe: Uses ConcurrentHashMap.putIfAbsent() for atomicity.
     *
     * @param token Idempotency token to check and store
     * @return true if token was stored (first time seen), false if duplicate
     */
    public boolean checkAndStore(IdempotencyToken token) {
        var tokenId = token.toUUID();
        var entry = new TokenEntry(clock.currentTimeMillis(), null);

        // Atomic check-and-store: putIfAbsent returns null if key was absent
        var existing = tokens.putIfAbsent(tokenId, entry);

        if (existing == null) {
            // Token was new
            tokensStored.incrementAndGet();
            log.debug("Stored new idempotency token: {}", tokenId);
            return true;
        } else {
            // Token already exists (duplicate)
            duplicatesRejected.incrementAndGet();
            log.debug("Rejected duplicate idempotency token: {}", tokenId);
            return false;
        }
    }

    /**
     * Check if a token ID is known (already stored).
     * <p>
     * Does not modify the store - read-only check.
     *
     * @param tokenId Token UUID to check
     * @return true if token is in the store, false otherwise
     */
    public boolean isKnown(UUID tokenId) {
        return tokens.containsKey(tokenId);
    }

    /**
     * Check if migration key is duplicate and store if new.
     * <p>
     * This checks application-level idempotency based on (entity, source, dest)
     * tuple, independent of timestamp or nonce. This prevents duplicate migrations
     * even if they are initiated at different times or with different tokens.
     *
     * @param token Idempotency token to check
     * @return true if migration was stored (first time), false if duplicate migration
     */
    public boolean checkAndStoreMigration(IdempotencyToken token) {
        var migrationKey = token.migrationKey();
        var entry = new TokenEntry(clock.currentTimeMillis(), token.toUUID());

        // Atomic check-and-store using migration key
        var existing = tokens.putIfAbsent(migrationKey, entry);

        if (existing == null) {
            // Migration was new
            tokensStored.incrementAndGet();
            log.debug("Stored new migration key: {}", migrationKey);
            return true;
        } else {
            // Migration already exists (duplicate)
            duplicatesRejected.incrementAndGet();
            log.debug("Rejected duplicate migration key: {}", migrationKey);
            return false;
        }
    }

    /**
     * Claim a migration request id (Luciferase-x42ck).
     * <p>
     * The first claim of an id owns the request and gets a future to complete. A claim of an id that is
     * running, or that succeeded less than the TTL ago, gets that request's future. A claim of an id that
     * failed, or whose success is older than the TTL, starts a new request. One exception: if a caller was told the
     * outcome of a request was unknown ({@link MigrationResult#outcomeUnknown()}) and it then failed, the next claim
     * gets that failure, and the one after it starts a new request.
     * <p>
     * An id belongs to one migration: a claim of a live id for a different entity, source or destination
     * gets an already-failed future with reason {@code REQUEST_ID_REUSED} and is not the owner, so the stored
     * result of the first migration is never reported for another one.
     *
     * @param requestId the caller's id, stable across its retries
     * @param entityId  the entity the request moves
     * @param sourceId  the source bubble
     * @param destId    the destination bubble
     * @return the future, and whether the caller must run the migration
     */
    public RequestClaim claimRequest(UUID requestId, String entityId, UUID sourceId, UUID destId) {
        var claim = claim(requestId, entityId, sourceId, destId, now());
        return new RequestClaim(claim.future(), claim.owner());
    }

    /** The store's clock: {@link CrossProcessMigration} takes a request's acceptance time from it. */
    long now() {
        return clock.currentTimeMillis();
    }

    /** {@link #claimRequest} at a time the caller has read from {@link #now}, with the request's answer. */
    Claim claim(UUID requestId, String entityId, UUID sourceId, UUID destId, long now) {
        var claim = new Claim[1];
        requests.compute(requestId, (id, existing) -> {
            if (existing != null && reusable(existing, now)) {
                claim[0] = repeatOf(existing, entityId, sourceId, destId);
                // A failure held for a repeat has now been read: forget it, so the next claim starts again
                var read = existing.future.isDone() && !existing.succeeded()
                           && existing.sameMigration(entityId, sourceId, destId);
                return read ? null : existing;
            }
            var fresh = new RequestEntry(entityId, sourceId, destId);
            claim[0] = new Claim(fresh.future, fresh.answer, true);
            return fresh;
        });
        return claim[0];
    }

    /** What a repeat of {@code requestId} would get, claiming nothing: null if the id is not remembered. */
    Claim remembered(UUID requestId, String entityId, UUID sourceId, UUID destId) {
        var existing = requests.get(requestId);
        if (existing == null || !reusable(existing, now())) {
            return null;
        }
        return repeatOf(existing, entityId, sourceId, destId);
    }

    /**
     * A caller of this request is about to be told its outcome is unknown: keep a failure until a repeat has read it,
     * so that the repeat learns it instead of starting the move again.
     *
     * @return false if the request that {@code future} belongs to is no longer remembered
     */
    boolean holdForRepeat(UUID requestId, CompletableFuture<MigrationResult> future) {
        var held = new boolean[1];
        requests.computeIfPresent(requestId, (id, entry) -> {
            if (entry.future == future) {
                entry.awaited = true;
                held[0] = true;
            }
            return entry;
        });
        return held[0];
    }

    private static Claim repeatOf(RequestEntry existing, String entityId, UUID sourceId, UUID destId) {
        if (existing.sameMigration(entityId, sourceId, destId)) {
            return new Claim(existing.future, existing.answer, false);
        }
        var reused = CompletableFuture.completedFuture(MigrationResult.failure(entityId, "REQUEST_ID_REUSED"));
        return new Claim(reused, reused, false);
    }

    private boolean reusable(RequestEntry entry, long now) {
        if (!entry.future.isDone()) {
            return true;
        }
        return entry.kept() && (now - entry.keptFrom(now)) <= ttlMs;
    }

    /**
     * Record how a claimed request ended: a success is kept for the TTL and returned to repeats of the id; a
     * failure, or no result, is forgotten so that the id can be used again (a failure whose outcome a caller was told
     * was unknown is first kept for one repeat to read, at most for the TTL). Only the claim that {@code future}
     * belongs to is touched: a late completion of an old claim cannot drop the entry of a newer one stored
     * under the same id.
     * <p>
     * Call it before completing {@code future}, so that whoever sees the future complete finds the request
     * recorded. The time to live of a success starts at its first record; recording it again changes nothing.
     * <p>
     * Precondition: the attempt that owns the claim has ended. The call does not look at whether {@code future} is
     * done, and a failure frees the id at once, so a call for an attempt that is still running would let a duplicate
     * start a second one.
     *
     * @param requestId the id passed to {@link #claimRequest}
     * @param future    the future {@link #claimRequest} returned to the owner
     * @param result    the result the request's future completes with, or null if it completes exceptionally
     */
    public void completeRequest(UUID requestId, CompletableFuture<MigrationResult> future, MigrationResult result) {
        var now = clock.currentTimeMillis();
        requests.computeIfPresent(requestId, (id, entry) -> {
            if (entry.future != future) {
                return entry;
            }
            if (result != null && (result.success() || entry.awaited)) {
                if (entry.completedAt < 0) {
                    entry.completedAt = now;
                }
                return entry;
            }
            return null;
        });
    }

    /** Number of migration requests remembered, running or finished (for monitoring and tests). */
    int requestCount() {
        return requests.size();
    }

    /**
     * Release the migration key that {@code token} acquired (for retry after failure, or on success).
     * <p>
     * Conditional on ownership: the key is removed only if it was stored by this very token. A migration
     * whose key expired and was re-acquired by a newer migration therefore cannot delete the newer one's key.
     *
     * @param token Idempotency token containing migration key
     * @return true if the key was removed, false if it was not found or belongs to another token
     */
    public boolean removeMigration(IdempotencyToken token) {
        var migrationKey = token.migrationKey();
        var owner = token.toUUID();
        var removedHere = new boolean[1];
        tokens.computeIfPresent(migrationKey, (k, entry) -> {
            if (owner.equals(entry.owner())) {
                removedHere[0] = true;
                return null;
            }
            return entry;
        });
        if (removedHere[0]) {
            log.debug("Removed migration key: {}", migrationKey);
        }
        return removedHere[0];
    }

    /**
     * Remove a token by UUID (for rollback scenarios).
     *
     * @param tokenId Token UUID to remove
     * @return true if token was removed, false if not found
     */
    public boolean remove(UUID tokenId) {
        var removed = tokens.remove(tokenId);
        if (removed != null) {
            log.debug("Removed token: {}", tokenId);
            return true;
        }
        return false;
    }

    /**
     * Remove expired tokens based on TTL.
     * <p>
     * Should be called periodically (e.g., every 60 seconds) to prevent
     * unbounded memory growth. Safe to call concurrently with other operations.
     * <p>
     * Thread-safe: Concurrent iteration and removal are safe with ConcurrentHashMap.
     * <p>
     * It also forgets the migration requests that finished: failed ones, and outcomes kept longer than the TTL.
     * {@link CrossProcessMigration} calls it every 60 seconds (Luciferase-x42ck), so the request table is bounded
     * by the migrations of one TTL.
     */
    public void cleanup() {
        var currentTime = clock.currentTimeMillis();
        var removed = 0;

        // Iterate and remove expired entries
        var iterator = tokens.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getValue().isExpired(ttlMs, currentTime)) {
                iterator.remove();
                removed++;
                tokensExpired.incrementAndGet();

                // Log in batches to avoid log spam
                if (removed % CLEANUP_BATCH_SIZE == 0) {
                    log.debug("Cleaned up {} expired idempotency tokens", removed);
                }
            }
        }

        // Migration requests: forget the failed ones and the successes older than the TTL
        requests.entrySet().removeIf(entry -> {
            var value = entry.getValue();
            if (!value.future.isDone()) {
                return false;
            }
            return !value.kept() || (currentTime - value.keptFrom(currentTime)) > ttlMs;
        });

        if (removed > 0) {
            log.debug("Cleanup complete: removed {} expired tokens, {} tokens remain", removed, tokens.size());
        }
    }

    /**
     * Get current statistics.
     *
     * @return Snapshot of current statistics
     */
    public IdempotencyStoreStats getStats() {
        return new IdempotencyStoreStats(tokensStored.get(), duplicatesRejected.get(), tokensExpired.get());
    }

    /**
     * Get current token count (including expired but not yet cleaned).
     *
     * @return Number of tokens currently in store
     */
    public int size() {
        return tokens.size();
    }

    /**
     * Clear all tokens (primarily for testing).
     */
    public void clear() {
        tokens.clear();
        requests.clear();
        tokensStored.set(0);
        duplicatesRejected.set(0);
        tokensExpired.set(0);
        log.debug("IdempotencyStore cleared");
    }
}
