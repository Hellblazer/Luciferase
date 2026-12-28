package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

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
