package com.hellblazer.luciferase.lucien.balancing.fault;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Assertion for a {@link RecoveryResult} that names its cause. A bare {@code assertTrue(result.success())} reports
 * only "expected true", and a test that checks something else first (a phase listener, a state) hides a failed
 * recovery behind that other message.
 */
final class RecoveryAssertions {

    private RecoveryAssertions() {
    }

    /** Fails with the result's status message, duration, attempts and cause when the recovery did not succeed. */
    static void assertRecovered(RecoveryResult result, String message) {
        if (!result.success()) {
            fail(message + " [recovery failed after " + result.durationMs() + " ms, attempts " + result.attemptsNeeded()
                 + ", strategy " + result.strategy() + ": " + result.statusMessage() + "]", result.failureReason());
        }
    }
}
