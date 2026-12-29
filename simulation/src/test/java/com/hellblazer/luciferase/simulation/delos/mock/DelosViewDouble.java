/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.delos.mock;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A Delos {@link View} whose view changes the test delivers. It keeps the listeners registered on it and calls them
 * from {@link #deliver}, on the calling thread.
 * <p>
 * As on a real view, the live context ({@code view().getContext()}) and the context a view change carries are two
 * different things: the live one has an identifier that never changes and this member's own opinion of who is active
 * ({@link #live}); the delivered one is a copy of the members of that view.
 *
 * @author hal.hildebrand
 */
public class DelosViewDouble {

    private final View                       view      = mock(View.class);
    private final DynamicContext<?>          context   = mock(DynamicContext.class);
    private final Digest                     contextId = DigestAlgorithm.DEFAULT.digest("context");
    private final List<Consumer<ViewChange>> listeners = new CopyOnWriteArrayList<>();

    private volatile List<Member> present = List.of();
    private volatile List<Member> active  = List.of();

    @SuppressWarnings({ "unchecked", "rawtypes" })
    public DelosViewDouble() {
        when(view.getContext()).thenReturn((DynamicContext) context);
        when(context.getId()).thenReturn(contextId);
        when(context.allMembers()).thenAnswer(invocation -> present.stream());
        when(context.active()).thenAnswer(invocation -> active.stream());
        doAnswer(invocation -> {
            listeners.add(invocation.getArgument(1));
            return null;
        }).when(view).register(anyString(), any(Consumer.class));
    }

    /** A member whose identifier is the digest of the name. */
    public static Member member(String name) {
        var member = mock(Member.class);
        when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest(name));
        return member;
    }

    public View view() {
        return view;
    }

    public Digest contextId() {
        return contextId;
    }

    /** Set what the live context answers: all the members it holds, and those of them it takes to be active. */
    public void live(Collection<Member> all, Collection<Member> reachable) {
        present = List.copyOf(all);
        active = List.copyOf(reachable);
    }

    /** Deliver a view change with this identifier and no members. */
    public void deliver(Digest diadem) {
        deliver(diadem, List.of(), List.of(), List.of());
    }

    /** Deliver a view change for a view of these members. */
    public void deliver(Digest diadem, Collection<Member> members) {
        deliver(diadem, members, List.of(), List.of());
    }

    /**
     * Deliver a view change to every registered listener.
     *
     * @param diadem  the new view's identifier
     * @param members the members of the new view
     * @param joining the members that are new in it
     * @param leaving the members of the view before that are not in it
     */
    public void deliver(Digest diadem, Collection<Member> members, Collection<Member> joining,
                        Collection<Member> leaving) {
        var copy = List.copyOf(members);
        var delivered = mock(Context.class);
        when(delivered.allMembers()).thenAnswer(invocation -> copy.stream());
        when(delivered.getMember(any(Digest.class))).thenAnswer(invocation -> copy.stream()
                                                                                 .filter(m -> m.getId()
                                                                                               .equals(invocation.getArgument(0)))
                                                                                 .findFirst()
                                                                                 .orElse(null));
        var change = new ViewChange(delivered, diadem, joining.stream().map(Member::getId).toList(),
                                    leaving.stream().map(Member::getId).toList());
        listeners.forEach(listener -> listener.accept(change));
    }
}
