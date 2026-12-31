/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;
import java.util.function.UnaryOperator;
import java.util.concurrent.CountDownLatch;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationTargetException;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Members of a group as main code makes them, each with its identity, stores and votes on disk, connected over TLS on
 * ports of this machine. All in one process.
 *
 * @author hal.hildebrand
 */
class NetworkNodeTest {

    private static final int      MEMBERS = 4;
    private static final Duration WAIT    = Duration.ofSeconds(30);

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    private Path directory;

    private final List<Member>  started  = new ArrayList<>();
    private final AtomicInteger sequence = new AtomicInteger();
    private       GroupPlan     plan;
    private       String        home;

    /** What the log of a member is told: the sequence numbers of the batches, in order. */
    private static final class Ledger implements OwnershipLog.Subscriber, NodeLog.Checkpointed {
        private final    List<Long>         decided  = new CopyOnWriteArrayList<>();
        private final    List<ApplyFailure> failures = new CopyOnWriteArrayList<>();
        private volatile boolean            unreadable;

        @Override
        public void decided(Batch batch, long height) {
            decided.add((long) batch.id().sequence());
        }

        @Override
        public void failed(ApplyFailure failure) {
            failures.add(failure);
        }

        @Override
        public synchronized byte[] checkpoint() {
            var bytes = ByteBuffer.allocate(decided.size() * Long.BYTES);
            decided.forEach(bytes::putLong);
            return bytes.array();
        }

        @Override
        public synchronized void restore(byte[] checkpoint, long height) {
            if (unreadable) {
                throw new IllegalArgumentException("unreadable");
            }
            var bytes = ByteBuffer.wrap(checkpoint);
            var restored = new ArrayList<Long>();
            while (bytes.hasRemaining()) {
                restored.add(bytes.getLong());
            }
            decided.clear();
            decided.addAll(restored);
        }
    }

    /** What the members made from now on use in place of their key event logs. */
    private UnaryOperator<KERL.AppendKERL> around = UnaryOperator.identity();

    /** A member of the group of this test: a node with what it was made of. */
    private final class Member {
        private final int               index;
        private final Ledger            ledger = new Ledger();
        private final ChoamOwnershipLog log;
        private final DiskIdentity      disk;
        private final NetworkNode       node;
        private volatile Runnable       votedOut = () -> {
        };
        private volatile Consumer<Set<Digest>> viewed = members -> {
        };
        private       boolean           closed;

        private Member(int index, NetworkNode.StartMode mode, NetworkNode.Rejoin rejoin) throws IOException {
            this.index = index;
            var home = node(index);
            var files = Files.createTempDirectory(home, "executor-");
            this.log = new ChoamOwnershipLog(files, Duration.ofSeconds(5));
            log.subscribe(ledger);
            log.checkpointed(ledger);
            this.disk = DiskIdentity.load(WorldPlan.keys(home), new SecureRandom(), WatchedIdentity.PASSWORD, around);
            var made = false;
            try {
                this.node = new NetworkNode(plan, index, disk.member(), home, null, mode, rejoin, log,
                                            members -> viewed.accept(members), (from, message) -> {
                }, () -> votedOut.run(), Clock.system());
                log.attach(node);
                made = true;
            } finally {
                if (!made) {
                    disk.close();
                }
            }
        }

        private void close() {
            if (!closed) {
                closed = true;
                node.close();
                disk.close();
            }
        }
    }

    @BeforeEach
    void useAHomeOfItsOwn() throws IOException {
        home = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(directory.resolve("home")).toString());
        var endpoints = IntStream.range(0, MEMBERS).mapToObj(i -> EndpointProvider.allocatePort()).toList();
        plan = new GroupPlan(WorldPlan.identities(directory, endpoints),
                             ChoamSettings.standard().withCheckpointDelta(3), ChoamSettings.DEFAULT_VIEWS,
                             DigestAlgorithm.DEFAULT.digest("NetworkNodeTest " + endpoints));
    }

    @AfterEach
    void endAll() {
        try {
            started.forEach(Member::close);
        } finally {
            System.setProperty("user.home", home);
        }
    }

    @Test
    @Timeout(60)
    void eachStartModeRefusesAStoreOrTheLackOfOneThatContradictsIt() throws IOException {
        var blocks = node(0).resolve("blocks");

        var resume = assertThrows(IllegalStateException.class, () -> member(0, NetworkNode.StartMode.RESUME));
        assertTrue(resume.getMessage().contains("RESUME"), resume.getMessage());
        assertEquals(List.of("identity"), directoriesAndFiles(node(0)), "a refused start writes nothing");

        member(0, NetworkNode.StartMode.FORM).close();
        assertTrue(Files.exists(blocks), "a node that was made has its store");
        var kept = Files.readAllBytes(blocks);
        for (var mode : List.of(NetworkNode.StartMode.FORM, NetworkNode.StartMode.JOIN)) {
            var refused = assertThrows(IllegalStateException.class, () -> member(0, mode));
            assertTrue(refused.getMessage().contains(mode.name()), refused.getMessage());
            assertTrue(Arrays.equals(kept, Files.readAllBytes(blocks)), "the store is left as it was: " + mode);
        }
        member(0, NetworkNode.StartMode.RESUME).close();

        // a store is never one alone: the consensus keys beside it are one too
        Files.delete(blocks);
        Files.createDirectories(node(0).resolve("blocks.consensus"));
        for (var mode : NetworkNode.StartMode.values()) {
            assertThrows(IllegalStateException.class, () -> member(0, mode), mode.name());
        }

        member(1, NetworkNode.StartMode.JOIN).close();
    }

    @Test
    @Timeout(60)
    void aNodeResumesOnlyWithItsStoreItsConsensusKeysAndItsVotes() throws IOException {
        member(0, NetworkNode.StartMode.FORM).close();
        member(0, NetworkNode.StartMode.RESUME).close();

        for (var needed : List.of("blocks.consensus", "view.votes")) {
            var there = node(0).resolve(needed);
            var aside = directory.resolve(needed + ".aside");
            Files.move(there, aside);
            var refused = assertThrows(IllegalStateException.class, () -> member(0, NetworkNode.StartMode.RESUME),
                                       needed);
            assertTrue(refused.getMessage().contains(needed), refused.getMessage());
            assertTrue(!Files.exists(there), "a refused start writes nothing");
            Files.move(aside, there);
        }
        member(0, NetworkNode.StartMode.RESUME).close();
    }

    /** What the view tells comes on its own threads, also while the node closes. */
    @Test
    @Timeout(60)
    void aClosedNodeHandsNoViewToChoamAndItsViewHasEnded() throws Exception {
        var members = form();
        var seen = new CopyOnWriteArrayList<Set<Digest>>();
        members.getFirst().viewed = seen::add;
        var node = members.getFirst().node;
        var change = new ViewChange(node.view().getContext(), DigestAlgorithm.DEFAULT.getOrigin(), List.of(),
                                    List.of());
        node.feed(change);
        assertEquals(1, seen.size(), "a change of the view it has is handed on");

        members.forEach(Member::close);

        for (var member : members) {
            assertTrue(member.node.view().awaitTermination(Duration.ZERO), "node " + member.index + " view threads");
        }
        node.feed(change);
        assertEquals(1, seen.size(), "nothing is handed to a CHOAM that is closed");
    }

    /** The launcher shuts the key event log down after this, and the view's threads read it. */
    @Test
    @Timeout(60)
    void closeWaitsForAThreadOfTheViewThatReadsTheKeyEventLog() throws Exception {
        var letGo = new CountDownLatch(1);
        var first = memberWithAViewThreadHeld(letGo);

        var closing = Thread.ofVirtual().start(first.node::close);
        try {
            // a slow host can only make this pass
            assertFalse(closing.join(Duration.ofSeconds(5)), "close returned with that thread at work");
        } finally {
            letGo.countDown();
        }
        assertTrue(closing.join(Duration.ofSeconds(30)), "close returns once the thread is done");
    }

    /**
     * The wait has an end. A thread that is still at work then reads the key event log still, and whoever has that log is
     * not to shut it down, so close says so where it is seen.
     */
    @Test
    @Timeout(60)
    void closeSaysAtErrorThatAThreadOfTheViewIsStillAtWork() throws Exception {
        var letGo = new CountDownLatch(1);
        var first = memberWithAViewThreadHeld(letGo);
        first.node.viewEnds = Duration.ofSeconds(1);
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(NetworkNode.class);
        var events = new ListAppender<ILoggingEvent>();
        events.list = new CopyOnWriteArrayList<>();
        events.start();
        logger.addAppender(events);
        try {
            var closing = Thread.ofVirtual().start(first.node::close);
            assertTrue(closing.join(Duration.ofSeconds(40)), "close gives up on the thread");

            assertTrue(events.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR && e.getFormattedMessage()
                                                                                          .contains("key event log")),
                       () -> "nothing at ERROR names the log: " + events.list);
        } finally {
            logger.detachAppender(events);
            letGo.countDown();
        }
    }

    /**
     * The first member of a group in which a thread of its view is in a read of its key event log, and stays there until
     * it is let go.
     */
    private Member memberWithAViewThreadHeld(CountDownLatch letGo) throws Exception {
        var armed = new AtomicBoolean();
        var held = new CountDownLatch(1);
        around = kerl -> holdingAViewThread(kerl, armed, held, letGo);
        var first = member(0, NetworkNode.StartMode.FORM);
        around = UnaryOperator.identity();
        var members = new ArrayList<>(List.of(first));
        for (int i = 1; i < MEMBERS; i++) {
            members.add(member(i, NetworkNode.StartMode.FORM));
        }
        start(members, false);
        await("the views", () -> members.stream().allMatch(m -> m.node.members().size() == MEMBERS));
        armed.set(true);
        members.getLast().close(); // the others change their view, and read the log for it
        assertTrue(held.await(30, TimeUnit.SECONDS), "a thread of the view has read the log");
        return first;
    }

    /** The first call on the log that a thread of a view makes, once armed, stays until it is let go. */
    private static KERL.AppendKERL holdingAViewThread(KERL.AppendKERL kerl, AtomicBoolean armed, CountDownLatch held,
                                                      CountDownLatch letGo) {
        return (KERL.AppendKERL) Proxy.newProxyInstance(KERL.AppendKERL.class.getClassLoader(),
                                                        new Class<?>[] { KERL.AppendKERL.class },
                                                        (proxy, method, arguments) -> {
            var stack = Thread.currentThread().getStackTrace();
            var ofAView = Arrays.stream(stack).anyMatch(f -> f.getClassName().startsWith(View.class.getName()))
                          && Arrays.stream(stack).anyMatch(f -> f.getClassName().startsWith(Threads.class.getName()));
            if (ofAView && armed.compareAndSet(true, false)) {
                held.countDown();
                // the view interrupts its threads as it stops, and this one is in the middle of a read
                while (letGo.getCount() > 0) {
                    try {
                        letGo.await();
                    } catch (InterruptedException e) {
                        // go on waiting
                    }
                }
            }
            try {
                return method.invoke(kerl, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** E6: the view's listeners run late, and one change can come after the next has been made. */
    @Test
    @Timeout(60)
    void aViewChangeThatIsNoLongerTheViewIsDropped() throws Exception {
        var members = form();
        var seen = new CopyOnWriteArrayList<Set<Digest>>();
        var first = members.getFirst();
        first.viewed = seen::add;
        DynamicContext<com.hellblazer.delos.membership.Member> stale = DynamicContext.<com.hellblazer.delos.membership.Member>newBuilder()
                                                                                    .setCardinality(MEMBERS)
                                                                                    .build();
        stale.activate(first.disk.member()); // one member of the four that the view has
        var before = first.node.members();

        first.node.feed(new ViewChange(stale, DigestAlgorithm.DEFAULT.getOrigin(), List.of(), List.of()));

        assertEquals(List.of(), seen);
        assertEquals(before, first.node.members());
    }

    @Test
    @Timeout(60)
    void aMemberRestartedWithItsStoreRejoinsTheGroupThatRuns() throws Exception {
        var members = form();
        var before = submit(members.getLast(), members);
        members.getFirst().close(); // the first of the plan, which started the group
        await("the others to leave it out", () -> members.subList(1, MEMBERS).stream().allMatch(
        m -> m.node.installedView().members().size() == MEMBERS - 1));

        var back = member(0, NetworkNode.StartMode.RESUME);
        back.node.startView();
        await("it to be in the view of all", () -> Stream.concat(Stream.of(back), members.subList(1, MEMBERS).stream())
                                                         .allMatch(m -> m.node.members().size() == MEMBERS));
        back.node.choam().start();
        await("it to take part", () -> back.node.choam().active());

        var all = List.of(back, members.get(1), members.get(2), members.get(3));
        var after = submit(back, all);
        assertTrue(back.ledger.decided.containsAll(List.of(before, after)), back.ledger.decided.toString());
    }

    @Test
    @Timeout(60)
    void aStoppedGroupStartsAgainFromAnotherNodeWhenTheFirstLostItsStore() throws Exception {
        var members = form();
        var before = submit(members.get(1), members);
        members.forEach(Member::close);
        Files.delete(node(0).resolve("blocks"));
        deleteTree(node(0).resolve("blocks.consensus"));

        var again = new ArrayList<Member>();
        again.add(member(0, NetworkNode.StartMode.JOIN));
        for (int i = 1; i < MEMBERS; i++) {
            again.add(member(i, NetworkNode.StartMode.RESUME));
        }
        again.getFirst().node.startView();
        again.subList(1, MEMBERS).forEach(m -> m.node.startViewAfterFullStop(1));
        await("the views", () -> again.stream().allMatch(m -> m.node.members().size() == MEMBERS));
        again.forEach(m -> m.node.choam().start());
        await("CHOAM", () -> again.stream().allMatch(m -> m.node.choam().active()));

        var after = submit(again.getFirst(), again);
        assertTrue(again.getFirst().ledger.decided.containsAll(List.of(before, after)),
                   again.getFirst().ledger.decided.toString());
    }

    @Test
    @Timeout(60)
    void aNodeThatCannotMakeItsNewViewHasNoViewAndReportsTheVote() throws Exception {
        var member = member(0, NetworkNode.StartMode.FORM, new NetworkNode.Rejoin(2, Duration.ofSeconds(60)));
        member.node.startView();
        await("its view", () -> member.node.installedView() != null);
        var reports = new AtomicInteger();
        member.votedOut = reports::incrementAndGet;
        member.node.views = () -> {
            throw new IllegalStateException("no view to be had");
        };

        member.node.comeBack();

        assertEquals(1, reports.get(), "reported, though no new view could be made");
        assertNull(member.node.installedView(), "the view it was voted out of is not handed out");
        assertTrue(member.node.failure().isCompletedExceptionally());
        assertTrue(member.node.failure().exceptionNow().getMessage().contains("in 2 attempts"),
                   member.node.failure().exceptionNow().getMessage());
    }

    /** Voted out again before it was back in: that is one more attempt, not the first of a new row. */
    @Test
    @Timeout(60)
    void theAttemptsDoNotStartOverWhenTheNewViewIsVotedOutToo() throws Exception {
        var member = member(0, NetworkNode.StartMode.JOIN, new NetworkNode.Rejoin(1, Duration.ofSeconds(60)));
        member.node.startView(); // nobody answers, so no attempt ends

        member.node.comeBack();
        assertTrue(!member.node.failure().isDone(), "one attempt is under way");
        member.node.comeBack();

        assertTrue(member.node.failure().isDone(), "the one attempt is used up");
        assertEquals(2, member.node.votedOutCount());
    }

    @Test
    @Timeout(60)
    void aReportThatThrowsDoesNotStopTheAttemptToJoin() throws Exception {
        var member = member(0, NetworkNode.StartMode.JOIN, new NetworkNode.Rejoin(1, Duration.ofSeconds(60)));
        member.node.startView();
        var first = member.node.view();
        member.votedOut = () -> {
            throw new IllegalStateException("it cannot be written down");
        };

        assertDoesNotThrow(member.node::comeBack);

        assertNotSame(first, member.node.view(), "a new view is on its way");
        assertTrue(!member.node.failure().isDone());
    }

    @Test
    @Timeout(60)
    void aStoppedGroupIsStartedByANodeThatKeptItsStore() throws IOException {
        var form = member(0, NetworkNode.StartMode.FORM);
        assertThrows(IllegalStateException.class, () -> form.node.startViewAfterFullStop(0));
        var join = member(1, NetworkNode.StartMode.JOIN);
        assertThrows(IllegalStateException.class, () -> join.node.startViewAfterFullStop(1));
        assertThrows(IndexOutOfBoundsException.class, () -> join.node.startViewAfterFullStop(MEMBERS));
    }

    @Test
    @Timeout(60)
    void aNodeLeavesTheUsersHomeAlone() throws IOException {
        var before = System.getProperty("user.home");
        member(0, NetworkNode.StartMode.FORM);
        assertEquals(before, System.getProperty("user.home"));
    }

    @Test
    @Timeout(60)
    void aLogThatFailsFailsTheNode() throws Exception {
        var member = member(0, NetworkNode.StartMode.FORM);
        assertTrue(!member.node.failure().isDone());
        member.ledger.unreadable = true;
        var told = new CompletableFuture<Boolean>();
        member.node.failure()
              .whenComplete((done, e) -> told.complete(member.log.lock().isHeldByCurrentThread()));

        member.log.restore(new byte[0], 4);

        await("the node's failure", () -> member.node.failure().isDone());
        assertTrue(member.node.failure().isCompletedExceptionally(), "the launcher is told to exit");
        assertTrue(member.node.failure().exceptionNow().getMessage().contains("height 4"),
                   member.node.failure().exceptionNow().getMessage());
        assertEquals(false, told.get(10, TimeUnit.SECONDS), "who is told does not hold the log up");
    }

    @Test
    @Timeout(60)
    void aMemberThatIsVotedOutJoinsAgainWithANewViewAndItsChoamGoesOn() throws Exception {
        var members = form();
        var before = submit(members.getFirst(), members);
        var out = members.getLast();
        var rest = members.subList(0, 3);
        var seen = out.node.installedView();
        assertNotNull(seen);
        assertEquals(MEMBERS, seen.members().size());
        var choam = out.node.choam();
        var first = out.node.view();

        // it answers no more, so the others vote it out; it is not told, so it goes on with the view it had
        out.node.view().stop();
        await("the others to leave it out", () -> rest.stream().allMatch(
        m -> m.node.installedView().members().size() == MEMBERS - 1));
        assertSame(seen, out.node.installedView());

        var told = new AtomicBoolean();
        var nothingYet = new AtomicBoolean();
        out.votedOut = () -> {
            nothingYet.set(out.node.installedView() == null);
            told.set(true);
        };
        tellVotedOut(out.node);

        assertTrue(told.get());
        assertTrue(nothingYet.get(), "the new view has not installed one, and the old one's is not handed out");
        await("it to be back in all views", () -> members.stream().allMatch(m -> {
            var installed = m.node.installedView();
            return installed != null && installed.members().size() == MEMBERS;
        }));
        assertNotSame(seen, out.node.installedView());
        assertEquals(1, out.node.votedOutCount());
        assertSame(choam, out.node.choam());
        assertTrue(!out.node.failure().isDone());

        var after = submit(out, members);
        assertTrue(out.ledger.decided.containsAll(List.of(before, after)), out.ledger.decided.toString());

        assertEquals(Set.of("choam"), listeners(first), "the view it left is not listened to any more");
        // the new view hands its changes to CHOAM, as the first did
        members.getFirst().close();
        await("the next change to reach its CHOAM", () -> out.node.members().size() == MEMBERS - 1);
    }

    /** The names under which something listens to a view. */
    @SuppressWarnings("unchecked")
    private static Set<String> listeners(View view) throws ReflectiveOperationException {
        var field = View.class.getDeclaredField("viewChangeListeners");
        field.setAccessible(true);
        return Set.copyOf(((Map<String, ?>) field.get(view)).keySet());
    }

    /** What a view does when the others tell it that they have voted it out. */
    @SuppressWarnings("unchecked")
    private static void tellVotedOut(NetworkNode node) throws ReflectiveOperationException {
        var field = View.class.getDeclaredField("votedOut");
        field.setAccessible(true);
        ((CompletableFuture<Digest>) field.get(node.view())).complete(node.id());
    }

    @Test
    @Timeout(60)
    void aGroupThatStoppedCompletelyResumesItsLogFromTheStoresItKept() throws Exception {
        var members = form();
        var before = new ArrayList<Long>();
        for (int i = 0; i < 8; i++) {
            before.add(submit(members.get(i % MEMBERS), members));
        }
        members.forEach(Member::close);

        var again = new ArrayList<Member>();
        for (int i = 0; i < MEMBERS; i++) {
            again.add(member(i, NetworkNode.StartMode.RESUME));
        }
        start(again, true);
        await("every member to have the log it had", () -> again.stream().allMatch(
        m -> m.ledger.decided.containsAll(before)));
        var after = submit(again.get(2), again);
        for (var member : again) {
            var decided = List.copyOf(member.ledger.decided);
            assertEquals(Stream.concat(before.stream(), Stream.of(after)).toList(),
                         decided.stream().filter(s -> before.contains(s) || s == after).toList(),
                         "node " + member.index + " holds each once, in order");
            assertEquals(List.of(), member.ledger.failures);
        }
    }

    @Test
    @Timeout(60)
    void aMemberThatJoinsWithoutAStoreGetsTheLog() throws Exception {
        var members = form();
        var before = submit(members.getFirst(), members);
        members.getLast().close();
        await("the others to leave it out", () -> members.subList(0, 3).stream().allMatch(
        m -> m.node.installedView().members().size() == MEMBERS - 1));
        Files.delete(node(3).resolve("blocks"));
        deleteTree(node(3).resolve("blocks.consensus"));

        var joined = member(3, NetworkNode.StartMode.JOIN);
        joined.node.startView();
        await("it to be in the view", () -> joined.node.members().size() == MEMBERS);
        joined.node.choam().start();
        await("it to take part", () -> joined.node.choam().active());
        var all = List.of(members.get(0), members.get(1), members.get(2), joined);

        var after = submit(joined, all);
        assertTrue(joined.ledger.decided.containsAll(List.of(before, after)), joined.ledger.decided.toString());
    }

    /** Make and start a new group, and wait until it orders transactions. */
    private List<Member> form() throws IOException {
        var members = new ArrayList<Member>();
        for (int i = 0; i < MEMBERS; i++) {
            members.add(member(i, NetworkNode.StartMode.FORM));
        }
        start(members, false);
        return members;
    }

    private void start(List<Member> members, boolean allStopped) {
        members.forEach(m -> {
            if (allStopped) {
                m.node.startViewAfterFullStop(0);
            } else {
                m.node.startView();
            }
        });
        await("the views", () -> members.stream().allMatch(m -> m.node.members().size() == members.size()));
        members.forEach(m -> m.node.choam().start());
        await("CHOAM", () -> members.stream().allMatch(m -> m.node.choam().active()));
    }

    private Member member(int index, NetworkNode.StartMode mode) throws IOException {
        return member(index, mode, NetworkNode.Rejoin.STANDARD);
    }

    private Member member(int index, NetworkNode.StartMode mode, NetworkNode.Rejoin rejoin) throws IOException {
        var member = new Member(index, mode, rejoin);
        started.add(member);
        return member;
    }

    /**
     * Submit through one member until a batch is decided, then wait until all have it. A submission during a view change
     * fails, and is made again as a new batch.
     *
     * @return the sequence number of the decided batch
     */
    private long submit(Member through, List<Member> all) throws InterruptedException {
        var deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            var next = sequence.incrementAndGet();
            var batch = new Batch(Batch.FORMAT, new BatchId(through.node.id(), 1, next), false, List.of(), null, 0,
                                  List.of(), List.of(), 0);
            try {
                through.log.submit(batch).get(10, TimeUnit.SECONDS);
                await("batch " + next + " everywhere", () -> all.stream().allMatch(
                m -> m.ledger.decided.contains((long) next)));
                return next;
            } catch (java.util.concurrent.ExecutionException | TimeoutException e) {
                // not decided: the next one
            }
        }
        throw new AssertionError("Nothing was decided through node " + through.index);
    }

    private void await(String what, BooleanSupplier condition) {
        assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, condition::getAsBoolean),
                   () -> "Waited in vain for " + what + ": " + started.stream()
                                                                      .map(m -> "%n%d closed=%s view=%s log=%s %s".formatted(
                                                                      m.index, m.closed, m.node.members().size(),
                                                                      m.ledger.decided, m.node.choam().logState()))
                                                                      .collect(Collectors.joining()));
    }

    private Path node(int index) {
        return directory.resolve("node-" + index);
    }

    private static List<String> directoriesAndFiles(Path in) throws IOException {
        try (var files = Files.list(in)) {
            return files.map(f -> f.getFileName().toString()).filter(f -> !f.startsWith("executor-")).sorted().toList();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
