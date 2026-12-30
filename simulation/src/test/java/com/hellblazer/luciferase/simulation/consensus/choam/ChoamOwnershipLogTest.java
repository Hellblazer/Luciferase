/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hand-over of blocks from CHOAM's thread, and what the log does when something in it throws. CHOAM only logs what
 * its executor throws, so the log has to turn every Throwable into a failure of its own (RDR-025, "Failures").
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ChoamOwnershipLogTest {

    private static final Digest HASH = DigestAlgorithm.DEFAULT.digest("block");

    @TempDir
    private Path directory;

    /** What the node of the log is told, and the state that its checkpoints are of. */
    private static final class Told implements OwnershipLog.Subscriber, NodeLog.Checkpointed {
        private final    List<BatchId>      decided  = new CopyOnWriteArrayList<>();
        private final    List<ApplyFailure> failures = new CopyOnWriteArrayList<>();
        private final    List<byte[]>       restored = new CopyOnWriteArrayList<>();
        private volatile Supplier<Throwable> onDecided;
        private volatile Supplier<Throwable> onRestore;
        private volatile Supplier<Throwable> onCheckpoint;
        private volatile byte[]              state    = { 1, 2, 3 };

        @Override
        public void decided(Batch batch, long height) {
            raise(onDecided);
            decided.add(batch.id());
        }

        @Override
        public void failed(ApplyFailure failure) {
            failures.add(failure);
        }

        @Override
        public byte[] checkpoint() {
            raise(onCheckpoint);
            return state;
        }

        @Override
        public void restore(byte[] checkpoint, long height) {
            raise(onRestore);
            restored.add(checkpoint);
        }

        private static void raise(Supplier<Throwable> with) {
            if (with == null) {
                return;
            }
            var thrown = with.get();
            if (thrown instanceof Error e) {
                throw e;
            }
            throw (RuntimeException) thrown;
        }
    }

    private final Told              told = new Told();
    private       ChoamOwnershipLog log;

    private ChoamOwnershipLog log() {
        log = new ChoamOwnershipLog(directory, Duration.ofSeconds(1));
        log.subscribe(told);
        log.checkpointed(told);
        return log;
    }

    static Stream<Supplier<Throwable>> thrown() {
        return Stream.of(() -> new IllegalStateException("the subscriber cannot"),
                         () -> new AssertionError("the subscriber cannot"),
                         () -> new StackOverflowError("the subscriber cannot"));
    }

    @ParameterizedTest
    @MethodSource("thrown")
    void aSubscriberThatThrowsIsAFailureAndNothingMoreIsDelivered(Supplier<Throwable> thrown) throws Exception {
        log();
        told.onDecided = thrown;
        var first = new CompletableFuture<Object>();
        var second = new CompletableFuture<Object>();

        assertDoesNotThrow(() -> block(5, first, second));
        told.onDecided = null;
        assertDoesNotThrow(() -> block(6, new CompletableFuture<>()));

        assertEquals(1, told.failures.size(), "one failure");
        assertEquals(ApplyFailure.Cause.APPLY_THREW, told.failures.getFirst().cause());
        assertEquals(5, told.failures.getFirst().height());
        assertEquals(List.of(), told.decided, "nothing after the failure is delivered");
        assertEquals(0, log.height(), "no block is in");
        first.get(10, TimeUnit.SECONDS);
        second.get(10, TimeUnit.SECONDS);
        assertFree();
        assertTrue(log.failed().isCompletedExceptionally(), "the process is told to exit");
    }

    @Test
    void whatABlockDoesIsSeenOnlyWhenItHasEnded() throws Exception {
        log();
        var submitter = new CompletableFuture<Object>();
        log.beginBlock(ULong.valueOf(7), HASH);
        log.execute(0, HASH, transaction(0), submitter);

        assertFalse(anotherThreadCanLock(), "a tick may not run between the batches of a block");
        assertFalse(submitter.isDone(), "the block is not in yet");

        log.endBlock(ULong.valueOf(7), HASH);
        assertFree();
        assertEquals(7, log.height());
        assertEquals(1, told.decided.size());
        submitter.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aBlockWithoutBatchesMovesTheHeight() throws Exception {
        log();
        log.beginBlock(ULong.valueOf(3), HASH);
        log.endBlock(ULong.valueOf(3), HASH);
        assertEquals(3, log.height());
        assertFree();
    }

    @Test
    void aTransactionThatIsNoBatchIsAFailure() throws Exception {
        log();
        var junk = Transaction.newBuilder().setContent(ByteString.copyFrom(new byte[] { 9, 9, 9, 9 })).build();
        log.beginBlock(ULong.valueOf(2), HASH);
        assertDoesNotThrow(() -> log.execute(0, HASH, junk, null));
        log.endBlock(ULong.valueOf(2), HASH);
        assertEquals(1, told.failures.size());
        assertTrue(log.failed().isCompletedExceptionally());
        assertFree();
    }

    @Test
    void noCheckpointIsWrittenOfAStateThatFailed() throws Exception {
        log();
        told.onDecided = () -> new IllegalStateException("half applied");
        block(5, new CompletableFuture<>());

        assertThrows(IllegalStateException.class, () -> log.checkpointer().apply(ULong.valueOf(5)));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(), files.toList(), "no file for it");
        }
    }

    @Test
    void restoringACheckpointLeavesNoFileBehind() throws Exception {
        log();
        var state = new byte[] { 4, 5, 6 };
        log.restorer().accept(header(9), checkpoint(state));

        assertEquals(List.of(), told.failures);
        assertEquals(1, told.restored.size());
        assertArrayEquals(state, told.restored.getFirst());
        assertEquals(9, log.height());
        assertNoFiles();
    }

    @Test
    void aCheckpointThatTheStateRefusesWithAnErrorIsAFailureAndLeavesNoFile() throws Exception {
        log();
        told.onRestore = () -> new AssertionError("unreadable");

        assertDoesNotThrow(() -> log.restorer().accept(header(9), checkpoint(new byte[] { 4 })));

        assertEquals(1, told.failures.size());
        assertEquals(9, told.failures.getFirst().height());
        assertTrue(log.failed().isCompletedExceptionally());
        assertNoFiles();
    }

    @Test
    void aCheckpointThatIsNotReadableIsAFailureAndLeavesNoFile() throws Exception {
        log();
        var junk = checkpointOfSegment(new byte[] { 0, 1, 2 });

        assertDoesNotThrow(() -> log.restorer().accept(header(9), junk));

        assertEquals(1, told.failures.size());
        assertEquals(0, told.restored.size(), "nothing is restored from it");
        assertNoFiles();
    }

    @Test
    void aCheckpointThatCannotBeWrittenIsAFailure() throws Exception {
        log = new ChoamOwnershipLog(directory.resolve("not-there"), Duration.ofSeconds(1));
        log.subscribe(told);
        log.checkpointed(told);

        assertThrows(UncheckedIOException.class, () -> log.checkpointer().apply(ULong.valueOf(5)));

        assertEquals(1, told.failures.size(), "one failure");
        assertEquals(5, told.failures.getFirst().height());
        assertTrue(log.failed().isCompletedExceptionally(), "the process is told to exit");
        assertFree();
    }

    @Test
    void aStateThatCannotBeCheckpointedIsAFailure() throws Exception {
        log();
        told.onCheckpoint = () -> new AssertionError("not in one piece");

        assertThrows(AssertionError.class, () -> log.checkpointer().apply(ULong.valueOf(5)));

        assertEquals(1, told.failures.size());
        assertTrue(log.failed().isCompletedExceptionally());
        assertNoFiles();
        assertFree();
    }

    /** The write throws when the file is there already: a state of no bytes at all is what makes it. */
    @Test
    void aCheckpointThatIsHalfWrittenIsLeftNowhere() throws Exception {
        log();
        told.state = null;

        assertThrows(NullPointerException.class, () -> log.checkpointer().apply(ULong.valueOf(5)));

        assertEquals(1, told.failures.size());
        assertNoFiles();
    }

    @Test
    void aBlockThatNeverEndedIsAFailureAndLetsTheLockGo() throws Exception {
        log();
        log.beginBlock(ULong.valueOf(4), HASH);
        log.execute(0, HASH, transaction(0), new CompletableFuture<>());

        log.beginBlock(ULong.valueOf(5), HASH);

        assertEquals(1, told.failures.size(), "half of a block is applied");
        assertEquals(4, told.failures.getFirst().height());
        assertTrue(log.failed().isCompletedExceptionally());
        assertFree();
        log.endBlock(ULong.valueOf(5), HASH);
        assertFree();
        assertEquals(0, log.height(), "neither block is in");
    }

    @Test
    void nothingIsRestoredAfterTheLogFailed() throws Exception {
        log();
        told.onDecided = () -> new IllegalStateException("half applied");
        block(5, new CompletableFuture<>());

        log.restorer().accept(header(9), checkpoint(new byte[] { 4 }));

        assertEquals(List.of(), told.restored, "the state is left as the failure left it");
        assertEquals(0, log.height());
        assertNoFiles();
    }

    private void assertNoFiles() throws IOException {
        try (var files = Files.list(directory)) {
            assertEquals(List.of(), files.toList());
        }
    }

    private void block(long height, CompletableFuture<?>... submitters) {
        log.beginBlock(ULong.valueOf(height), HASH);
        for (int i = 0; i < submitters.length; i++) {
            log.execute(i, HASH, transaction(i), submitters[i]);
        }
        log.endBlock(ULong.valueOf(height), HASH);
    }

    private static Transaction transaction(int sequence) {
        var batch = new Batch(Batch.FORMAT, new BatchId(DigestAlgorithm.DEFAULT.digest("node"), 1, sequence + 1), false,
                              List.of(), null, 0, List.of(), List.of(), 0);
        var message = BytesValue.of(ByteString.copyFrom(OwnershipCodec.encode(batch)));
        return Transaction.newBuilder().setContent(message.toByteString()).build();
    }

    private boolean anotherThreadCanLock() throws InterruptedException {
        var taken = new boolean[1];
        var thread = Thread.ofPlatform().start(() -> {
            if (log.lock().tryLock()) {
                taken[0] = true;
                log.lock().unlock();
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(10)));
        return taken[0];
    }

    private void assertFree() throws InterruptedException {
        assertTrue(anotherThreadCanLock(), "the lock is not held after the block");
    }

    private static HashedBlock header(long height) {
        return new HashedBlock(DigestAlgorithm.DEFAULT,
                               Block.newBuilder().setHeader(Header.newBuilder().setHeight(height)).build());
    }

    private static CheckpointState checkpoint(byte[] state) {
        var zipped = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(zipped)) {
            out.write(state);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return checkpointOfSegment(zipped.toByteArray());
    }

    /**
     * A checkpoint of one segment. Built reflectively: the constructor's second parameter is an H2 MVMap, and naming that
     * type here would make H2 a dependency of this module's tests, which dependency:analyze refuses.
     */
    @SuppressWarnings("unchecked")
    private static CheckpointState checkpointOfSegment(byte[] segment) {
        try {
            var store = Class.forName("org.h2.mvstore.MVStore").getMethod("open", String.class).invoke(null, new Object[] { null });
            var map = (Map<Integer, byte[]>) store.getClass().getMethod("openMap", String.class).invoke(store, "c");
            map.put(0, segment);
            return (CheckpointState) CheckpointState.class.getConstructors()[0].newInstance(
            Checkpoint.getDefaultInstance(), map);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
