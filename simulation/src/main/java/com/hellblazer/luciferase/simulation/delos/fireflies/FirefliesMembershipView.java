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

package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Real Fireflies-based implementation of MembershipView.
 * <p>
 * Wraps a Delos Fireflies View to provide cluster membership information
 * and notifications. Adapts Delos ViewChange events (using Digests) to
 * our MembershipView.ViewChange format (using Members).
 * <p>
 * The view identifier and the installed view are those of the last view change Delos delivered here (RDR-025 phase 0,
 * D13). {@link View#getCurrentViewId()} is not used: before the first view it answers a bootstrap identifier, and it
 * answers no members. So:
 * <ul>
 * <li>both are null until the first view change arrives;</li>
 * <li>an adapter made after its node joined stays null until the membership next changes. Make the adapter before
 * {@code View.start};</li>
 * <li>Delos gives one registration the view changes one at a time, in the order the views were installed (0.5.2 and
 * later), so the last one delivered is the newest;</li>
 * <li>a view with the same members as the one before is not announced, so a member that restarts and is admitted again
 * before the others leave it out causes no view change;</li>
 * <li>a member that is voted out is told of no more views (see {@link View#votedOut()}): its adapter keeps the last one
 * it was given;</li>
 * <li>the identifier names a set of members, not one installation: a membership that returns to an earlier set has that
 * view's identifier again. {@link #installedView()} answers a new object for every announcement.</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class FirefliesMembershipView implements MembershipView<Member>, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(FirefliesMembershipView.class);

    private final View                               view;
    /**
     * Stable reference to the Delos view-change listener so {@link #close()} can deregister it.
     * Without this, the listener (which captures {@code this}) is a permanent GC root from the
     * long-lived Delos View, leaking every FirefliesMembershipView ever created (Luciferase-zwyf2).
     */
    private final Consumer<com.hellblazer.delos.context.ViewChange> delosListener = this::handleDelosViewChange;
    private final List<Consumer<ViewChange<Member>>> listeners = new CopyOnWriteArrayList<>();
    // Luciferase-0frcy.36: Digest→Member cache of previously-seen members. A leaving member is no
    // longer present in the NEW post-change DynamicContext, so it cannot be resolved via
    // context.getMember(digest). We resolve leaving Digests from this cache (the previous-view
    // snapshot) instead, otherwise ViewChange.left is always empty in production.
    private final Map<Digest, Member>                knownMembers = new ConcurrentHashMap<>();
    // Written on a Delos notification thread, read on any thread. One field, so that the identifier and the members read
    // from it are always those of one view
    private volatile InstalledView<Member>           installed;

    /**
     * Create a new FirefliesMembershipView wrapping a Delos Fireflies View.
     *
     * @param view the Delos Fireflies View to wrap
     */
    public FirefliesMembershipView(View view) {
        this.view = view;

        // The members already there, so that their departure is reported though this adapter never saw them join. Read
        // before registering, so that it cannot bring back a member that a delivered view change has removed
        getMembers().forEach(this::remember);

        // Register with Delos View to receive ViewChange notifications
        // Use a unique key based on this instance
        var listenerKey = "FirefliesMembershipView-" + UUID.randomUUID();
        view.register(listenerKey, delosListener);
    }

    /**
     * Deregister the Delos view-change listener so this adapter can be garbage-collected and stops
     * receiving notifications. Idempotent. Callers own the lifecycle and must close when done
     * (Luciferase-zwyf2).
     */
    @Override
    public void close() {
        view.deregister(delosListener);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Stream<Member> getMembers() {
        // Get the DynamicContext from the View
        // The context contains Participants which extend Member
        // We cast the stream directly rather than individual elements
        var context = view.getContext();
        return (Stream<Member>) (Stream<? extends Member>) context.allMembers();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Stream<Member> activeMembers() {
        // active() excludes evicted-but-not-yet-GC'd members that allMembers() still returns.
        // Authorization gates MUST use this set, not getMembers() — see MembershipView javadoc
        // (RDR-005 / Luciferase-ah3). Same Participant-extends-Member cast as getMembers().
        var context = view.getContext();
        return (Stream<Member>) (Stream<? extends Member>) context.active();
    }

    /**
     * {@inheritDoc}
     * <p>
     * The listeners run inline in this adapter's one registration on the Delos view, so a listener that blocks delays
     * the next installed view. Work that can block registers on the Delos {@link View} itself.
     */
    @Override
    public void addListener(Consumer<ViewChange<Member>> listener) {
        listeners.add(listener);
    }

    @Override
    public InstalledView<Member> installedView() {
        return installed;
    }

    /**
     * Get current view ID (diadem) for proposal tagging.
     * <p>
     * Phase 7G Day 1: Committee Consensus integration.
     * This ID is used to prevent double-commit race conditions across view boundaries.
     *
     * @return the identifier of the last view change received, or null before the first
     */
    public Digest getCurrentViewId() {
        var current = installed;
        return current == null ? null : current.viewId();
    }

    /**
     * Handle ViewChange notifications from Delos Fireflies.
     * <p>
     * Converts Delos ViewChange (using Digests) to our ViewChange format (using Members).
     *
     * @param delosChange the ViewChange from Delos
     */
    @SuppressWarnings("unchecked")
    private void handleDelosViewChange(com.hellblazer.delos.context.ViewChange delosChange) {
        // A copy of the context as of this view; its members are Participants, which implement Member
        var context = delosChange.context();

        // Convert joining Digests to Members from the NEW context (joiners ARE present there).
        // Cache each joiner so a future departure can be resolved after it leaves the context.
        var joinedMembers = new ArrayList<Member>();
        for (var digest : delosChange.joining()) {
            var member = (Member) context.getMember(digest);
            if (member != null) {
                joinedMembers.add(member);
                // Cache by the leaving Digest key. Prefer the member's own id, but fall back to
                // the join Digest so departures still resolve even if getId() is unavailable.
                var key = member.getId() != null ? member.getId() : digest;
                knownMembers.put(key, member);
            }
        }

        // Luciferase-0frcy.36: resolve leaving Digests from the previous-view cache, NOT from the
        // new context (which no longer contains them — that was the bug that made `left` always
        // empty). Remove each resolved member from the cache after teardown.
        var leftMembers = new ArrayList<Member>();
        for (var digest : delosChange.leaving()) {
            var member = knownMembers.remove(digest);
            if (member == null) {
                // Fall back to the new context in case the member is somehow still resolvable.
                member = (Member) context.getMember(digest);
            }
            if (member != null) {
                leftMembers.add(member);
            }
        }

        var members = ((Stream<?>) context.allMembers()).map(Member.class::cast).collect(Collectors.toSet());
        members.forEach(this::remember);

        // Published before the listeners run, so that one asking for the view gets this one
        installed = new InstalledView<>(delosChange.diadem(), members);

        // A listener that throws must not take the view change from those after it
        var change = new ViewChange<Member>(joinedMembers, leftMembers, delosChange.diadem());
        for (var listener : listeners) {
            try {
                listener.accept(change);
            } catch (Exception e) {
                log.error("Error in view change listener for view {}", change.viewId(), e);
            }
        }
    }

    private void remember(Member member) {
        var id = member.getId();
        if (id != null) {
            knownMembers.putIfAbsent(id, member);
        }
    }
}
