package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link FaultHandler} says of status and event delivery, held by every implementation. How many reports escalate
 * a partition is each implementation's own, so the transitions here are the ones both make from a single call.
 */
class FaultHandlerContractTest {

    static Stream<Named<Supplier<FaultHandler>>> handlers() {
        return Stream.of(
        Named.of("SimpleFaultHandler", () -> new SimpleFaultHandler(FaultConfiguration.defaultConfig())),
        Named.of("DefaultFaultHandler", () -> new DefaultFaultHandler(FaultConfiguration.defaultConfig(),
                                                                      new InMemoryPartitionTopology())));
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aPartitionNobodyReportedIsUnknown(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();

        assertNull(handler.checkHealth(id));
        assertNull(handler.getPartitionView(id));
        assertNull(handler.getMetrics(id));
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void nothingIsDeliveredBeforeTheStart(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        var delivered = subscribe(handler);
        var id = UUID.randomUUID();

        handler.markHealthy(id);
        handler.reportPartitionFailed(id);

        assertEquals(PartitionStatus.FAILED, handler.checkHealth(id), "the status changes all the same");
        handler.start();
        assertEquals(List.of(), delivered, "and is not delivered later");

        handler.markHealthy(id);
        assertEquals(List.of("FAILED -> HEALTHY"), delivered, "the subscription was kept");
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void eachTransitionIsDeliveredOnceOnTheThreadThatMakesItBeforeTheCallReturns(Supplier<FaultHandler> supplier)
    throws Exception {
        var handler = supplier.get();
        handler.start();
        var delivered = subscribe(handler);
        var threads = new ArrayList<Thread>();
        handler.subscribeToChanges(event -> threads.add(Thread.currentThread()));
        var id = UUID.randomUUID();

        handler.markHealthy(id);
        assertEquals(List.of("HEALTHY -> HEALTHY"), delivered, "registered");

        var reporter = CompletableFuture.supplyAsync(() -> {
            handler.reportPartitionFailed(id);
            return Thread.currentThread();
        }, command -> new Thread(command, "reporter").start()).get(60, TimeUnit.SECONDS);
        assertEquals(List.of("HEALTHY -> HEALTHY", "HEALTHY -> FAILED"), delivered);
        assertNotSame(Thread.currentThread(), reporter);
        assertEquals(List.of(Thread.currentThread(), reporter), threads);

        handler.reportPartitionFailed(id);
        assertEquals(2, delivered.size(), "already failed: no transition");

        handler.markHealthy(id);
        handler.markHealthy(id);
        assertEquals(List.of("HEALTHY -> HEALTHY", "HEALTHY -> FAILED", "FAILED -> HEALTHY"), delivered);
    }

    /**
     * A listener may wait for another thread's report on the same partition: no lock of the partition's is held while
     * it runs, and what that report changed is delivered after what is being delivered, in the order it happened.
     */
    @ParameterizedTest
    @MethodSource("handlers")
    void aListenerMayWaitForAnotherThreadThatReportsOnTheSamePartition(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.markHealthy(id);
        var returned = new AtomicBoolean();
        handler.subscribeToChanges(event -> {
            if (event.newStatus() == PartitionStatus.FAILED) {
                var other = new Thread(() -> handler.markHealthy(id), "other-reporter");
                other.start();
                try {
                    returned.set(other.join(Duration.ofSeconds(10)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        var delivered = subscribe(handler);

        handler.reportPartitionFailed(id);

        assertTrue(returned.get(), "the other thread's report returned while the listener waited for it");
        assertEquals(List.of("HEALTHY -> FAILED", "FAILED -> HEALTHY"), delivered, "in the order they happened");
        assertEquals(PartitionStatus.HEALTHY, handler.checkHealth(id));
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aCompletedRecoveryIsDeliveredOnce(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.reportPartitionFailed(id);
        var delivered = subscribe(handler);

        handler.notifyRecoveryComplete(id, true);

        assertEquals(PartitionStatus.HEALTHY, handler.checkHealth(id));
        assertEquals(List.of("FAILED -> HEALTHY"), delivered);
        assertEquals(1, handler.getMetrics(id).successfulRecoveries());
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aFailedRecoveryLeavesThePartitionFailedAndIsDelivered(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.registerRecovery(id, new CountingRecovery(true, false));
        handler.reportPartitionFailed(id);
        assertFalse(handler.initiateRecovery(id).join());
        var delivered = subscribe(handler);

        handler.notifyRecoveryComplete(id, false);
        handler.notifyRecoveryComplete(id, false);

        assertEquals(PartitionStatus.FAILED, handler.checkHealth(id));
        assertEquals(List.of("FAILED -> FAILED"), delivered, "one recovery, one outcome");
        assertEquals(1, handler.getMetrics(id).failedRecoveries());
        assertEquals(0, handler.getMetrics(id).successfulRecoveries());
    }

    /**
     * {@code false} from {@link FaultHandler#initiateRecovery} also means that nothing ran, and whoever reports it as a
     * failure reports a recovery there never was.
     */
    @ParameterizedTest
    @MethodSource("handlers")
    void aFailureReportedWithNoRecoveryRunningChangesNothing(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var healthy = UUID.randomUUID();
        var declined = UUID.randomUUID();
        handler.registerRecovery(healthy, new CountingRecovery());
        handler.registerRecovery(declined, new CountingRecovery(false));
        handler.markHealthy(healthy);
        handler.reportPartitionFailed(declined);
        var delivered = subscribe(handler);

        assertFalse(handler.initiateRecovery(healthy).join());
        handler.notifyRecoveryComplete(healthy, false);
        assertFalse(handler.initiateRecovery(declined).join());
        handler.notifyRecoveryComplete(declined, false);

        assertEquals(PartitionStatus.HEALTHY, handler.checkHealth(healthy));
        assertEquals(PartitionStatus.FAILED, handler.checkHealth(declined));
        assertEquals(List.of(), delivered);
        assertEquals(0, handler.getMetrics(healthy).failedRecoveries());
        assertEquals(0, handler.getMetrics(declined).failedRecoveries());
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aRecoveryThatFailsOnceThePartitionIsHealthyAgainIsCountedAndDoesNotFailIt(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.registerRecovery(id, new CountingRecovery(true, false));
        handler.reportPartitionFailed(id);
        assertFalse(handler.initiateRecovery(id).join());
        handler.markHealthy(id);
        var delivered = subscribe(handler);

        handler.notifyRecoveryComplete(id, false);

        assertEquals(PartitionStatus.HEALTHY, handler.checkHealth(id));
        assertEquals(List.of("HEALTHY -> HEALTHY"), delivered);
        assertEquals(1, handler.getMetrics(id).failedRecoveries());
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void recoveryWithNothingRegisteredIsRefusedByTheCall(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();

        assertThrows(IllegalStateException.class, () -> handler.initiateRecovery(id), "of an unknown partition");
        handler.reportPartitionFailed(id);
        assertThrows(IllegalStateException.class, () -> handler.initiateRecovery(id), "of a failed one");
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aRegisteredRecoveryRunsOnlyForASuspectedOrFailedPartition(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        var recovery = new CountingRecovery();
        handler.registerRecovery(id, recovery);

        assertFalse(handler.initiateRecovery(id).join(), "unknown");
        handler.markHealthy(id);
        assertFalse(handler.initiateRecovery(id).join(), "healthy");
        assertEquals(0, recovery.runs.get());

        handler.reportPartitionFailed(id);
        assertTrue(handler.initiateRecovery(id).join());
        handler.notifyRecoveryComplete(id, true);

        assertEquals(1, recovery.runs.get());
        var metrics = handler.getMetrics(id);
        assertEquals(1, metrics.recoveryAttempts());
        assertEquals(1, metrics.successfulRecoveries(), "counted once over the two calls");
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void anAttemptSaysWhatBecameOfIt(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var unknown = UUID.randomUUID();
        handler.registerRecovery(unknown, new CountingRecovery());
        assertEquals(RecoveryOutcome.DECLINED, handler.attemptRecovery(unknown).join(), "a partition not known");

        assertEquals(RecoveryOutcome.NOT_RUN, outcome(handler, new CountingRecovery(), false), "a healthy one");
        assertEquals(RecoveryOutcome.SUCCEEDED, outcome(handler, new CountingRecovery(), true));
        assertEquals(RecoveryOutcome.FAILED, outcome(handler, new CountingRecovery(true, false), true));
        assertEquals(RecoveryOutcome.DECLINED, outcome(handler, new CountingRecovery(false), true));
        var throwing = new CountingRecovery();
        throwing.throwsFromRecover = true;
        assertEquals(RecoveryOutcome.FAILED, outcome(handler, throwing, true), "a strategy that throws");
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aRecoveryThatThrowsOnTheCallingThreadIsAStartedRecoveryThatFailed(Supplier<FaultHandler> supplier) {
        var throwing = new CountingRecovery();
        throwing.throwsOnCall = true;
        assertStartedAndFailed(supplier, throwing);
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aStrategyThatThrowsWhenAskedWhetherItCanIsAStartedRecoveryThatFailed(Supplier<FaultHandler> supplier) {
        var throwing = new CountingRecovery();
        throwing.whenAsked = () -> {
            throw new IllegalStateException("configured to throw");
        };
        assertStartedAndFailed(supplier, throwing);
        assertEquals(0, throwing.runs.get(), "a strategy that could not say is not run");
    }

    /** The attempt completes with FAILED, and reporting that is counted and delivered once, as for a failed future. */
    private static void assertStartedAndFailed(Supplier<FaultHandler> supplier, PartitionRecovery recovery) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.registerRecovery(id, recovery);
        handler.reportPartitionFailed(id);

        assertEquals(RecoveryOutcome.FAILED, handler.attemptRecovery(id).join());
        var delivered = subscribe(handler);
        handler.notifyRecoveryComplete(id, false);
        handler.notifyRecoveryComplete(id, false);

        assertEquals(1, handler.getMetrics(id).recoveryAttempts());
        assertEquals(1, handler.getMetrics(id).failedRecoveries());
        assertEquals(List.of("FAILED -> FAILED"), delivered, "one recovery, one outcome");
    }

    /** What becomes of {@code recovery} for a partition of its own, failed or healthy. */
    private static RecoveryOutcome outcome(FaultHandler handler, PartitionRecovery recovery, boolean failed) {
        var id = UUID.randomUUID();
        handler.registerRecovery(id, recovery);
        handler.markHealthy(id);
        if (failed) {
            handler.reportPartitionFailed(id);
        }
        return handler.attemptRecovery(id).join();
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void aDeclinedRecoveryIsNeitherCountedNorAnnounced(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        var recovery = new CountingRecovery(false);
        handler.registerRecovery(id, recovery);
        handler.reportPartitionFailed(id);
        var delivered = subscribe(handler);

        assertFalse(handler.initiateRecovery(id).join());

        assertEquals(0, recovery.runs.get());
        assertEquals(0, handler.getMetrics(id).recoveryAttempts(), "no recovery started");
        assertEquals(List.of(), delivered, "so none is announced");
    }

    /** The status is decided with the start: one marked healthy while its strategy was being asked is left alone. */
    @ParameterizedTest
    @MethodSource("handlers")
    void aPartitionMarkedHealthyWhileItsRecoveryIsBeingStartedIsNotRecovered(Supplier<FaultHandler> supplier)
    throws Exception {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        var recovery = new CountingRecovery(true);
        recovery.whenAsked = () -> {
            asked.countDown();
            try {
                assertTrue(answer.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        handler.registerRecovery(id, recovery);
        handler.reportPartitionFailed(id);
        var delivered = subscribe(handler);

        var starting = new CompletableFuture<Boolean>();
        var starter = new Thread(() -> handler.initiateRecovery(id).whenComplete((ran, thrown) -> {
            if (thrown == null) {
                starting.complete(ran);
            } else {
                starting.completeExceptionally(thrown);
            }
        }));
        starter.setDaemon(true);
        starter.start();
        assertTrue(asked.await(10, TimeUnit.SECONDS));
        handler.markHealthy(id);
        answer.countDown();

        assertFalse(starting.get(10, TimeUnit.SECONDS));
        assertEquals(0, recovery.runs.get());
        assertEquals(0, handler.getMetrics(id).recoveryAttempts());
        assertEquals(List.of("FAILED -> HEALTHY"), delivered, "nothing announced after it was marked healthy");
    }

    /** What a listener raises on its own partition is delivered after the event it was given, in order. */
    @ParameterizedTest
    @MethodSource("handlers")
    void anEventAListenerRaisesIsDeliveredAfterTheOneItWasGiven(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var id = UUID.randomUUID();
        handler.markHealthy(id);
        var seen = new ArrayList<String>();
        handler.subscribeToChanges(event -> {
            seen.add("in " + event.newStatus());
            if (event.newStatus() == PartitionStatus.FAILED) {
                handler.markHealthy(id);
            }
            seen.add("out " + event.newStatus());
        });

        handler.reportPartitionFailed(id);

        assertEquals(List.of("in FAILED", "out FAILED", "in HEALTHY", "out HEALTHY"), seen);
    }

    /** A recovery that ends at once, or declines, and counts how often it ran. */
    private static final class CountingRecovery implements PartitionRecovery {
        private final AtomicInteger runs = new AtomicInteger();
        private final boolean       accepts;

        private final boolean       succeeds;
        private volatile Runnable   whenAsked = () -> {
        };
        private volatile boolean    throwsFromRecover;
        private volatile boolean    throwsOnCall;

        private CountingRecovery() {
            this(true);
        }

        private CountingRecovery(boolean accepts) {
            this(accepts, true);
        }

        private CountingRecovery(boolean accepts, boolean succeeds) {
            this.accepts = accepts;
            this.succeeds = succeeds;
        }

        @Override
        public CompletableFuture<RecoveryResult> recover(UUID partitionId, FaultHandler handler) {
            runs.incrementAndGet();
            if (throwsOnCall) {
                throw new IllegalStateException("configured to throw");
            }
            if (throwsFromRecover) {
                return CompletableFuture.failedFuture(new IllegalStateException("configured to throw"));
            }
            return CompletableFuture.completedFuture(
            succeeds ? RecoveryResult.success(partitionId, 0L, getStrategyName(), 1)
                     : RecoveryResult.failure(partitionId, 0L, getStrategyName(), 1, "configured to fail", null));
        }

        @Override
        public boolean canRecover(UUID partitionId, FaultHandler handler) {
            whenAsked.run();
            return accepts;
        }

        @Override
        public String getStrategyName() {
            return "counting";
        }

        @Override
        public FaultConfiguration getConfiguration() {
            return FaultConfiguration.defaultConfig();
        }
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void stopDropsEverySubscription(Supplier<FaultHandler> supplier) {
        var handler = supplier.get();
        handler.start();
        var delivered = subscribe(handler);
        var id = UUID.randomUUID();

        handler.stop();
        handler.reportPartitionFailed(id);
        handler.start();
        handler.markHealthy(id);

        assertEquals(List.of(), delivered);
    }

    private static List<String> subscribe(FaultHandler handler) {
        var delivered = new ArrayList<String>();
        handler.subscribeToChanges(event -> delivered.add(event.oldStatus() + " -> " + event.newStatus()));
        return delivered;
    }
}
