// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.distributed;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** A batch timeout whose flush fails is logged, and fails the requests it had taken. */
class BatchFlushTimerFailureTest {

    @Test
    void aBatchTimeoutThatCannotFlushFailsItsRequestsAndIsLogged() throws Exception {
        var scheduler = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(scheduler)
                                             .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        doReturn(true).when(scheduler).awaitTermination(anyLong(), any(TimeUnit.class));
        var discovery = new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:1";
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of();
            }
        };
        var client = new BalanceCoordinatorClient(1, discovery, 10, 100L, GrpcCredentialFactory.insecureChannel());
        var batchScheduler = BalanceCoordinatorClient.class.getDeclaredField("batchScheduler");
        batchScheduler.setAccessible(true);
        ((ScheduledExecutorService) batchScheduler.get(client)).shutdownNow();
        batchScheduler.set(client, scheduler);
        var logger = (Logger) LoggerFactory.getLogger(BalanceCoordinatorClient.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var response = client.requestRefinementBatched(0, 1L, 1, 1, List.of());
            var flush = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).schedule(flush.capture(), anyLong(), any(TimeUnit.class));
            var field = BalanceCoordinatorClient.class.getDeclaredField("virtualExecutor");
            field.setAccessible(true);
            ((ExecutorService) field.get(client)).shutdown();      // it takes no more work

            flush.getValue().run();

            assertTrue(response.isCompletedExceptionally(), "nothing else will ever complete it");
            assertEquals(RejectedExecutionException.class, response.handle((r, t) -> t.getClass()).join());
            assertEquals(1, appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count(),
                         appender.list.toString());
        } finally {
            logger.detachAppender(appender);
            client.shutdown();
        }
    }

    @Test
    void anErrorWhileSendingABatchFailsEveryRequestInItAndIsLogged() throws Exception {
        var discovery = mock(BalanceCoordinatorClient.ServiceDiscovery.class);
        doThrow(new InternalError("injected")).when(discovery).getEndpoint(anyInt());
        var client = new BalanceCoordinatorClient(1, discovery, 2, 60_000L, GrpcCredentialFactory.insecureChannel());
        var logger = (Logger) LoggerFactory.getLogger(BalanceCoordinatorClient.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var first = client.requestRefinementBatched(0, 1L, 1, 1, List.of());
            var second = client.requestRefinementBatched(0, 2L, 1, 1, List.of());      // the batch is full

            for (var response : List.of(first, second)) {
                var failure = assertThrows(ExecutionException.class, () -> response.get(30, TimeUnit.SECONDS));
                assertEquals(InternalError.class, failure.getCause().getClass());
            }
            assertEquals(1, appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count(),
                         appender.list.toString());
        } finally {
            logger.detachAppender(appender);
            client.shutdown();
        }
    }
}
