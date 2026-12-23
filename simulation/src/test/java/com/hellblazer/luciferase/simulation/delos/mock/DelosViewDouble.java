/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.delos.mock;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A Delos {@link View} whose view changes the test delivers. It keeps the listeners registered on it and calls them
 * from {@link #deliver}. Its context identifier is set and never changes, as on a real view.
 *
 * @author hal.hildebrand
 */
public class DelosViewDouble {

    private final View                       view      = mock(View.class);
    private final DynamicContext<?>          context   = mock(DynamicContext.class);
    private final Digest                     contextId = DigestAlgorithm.DEFAULT.digest("context");
    private final List<Consumer<ViewChange>> listeners = new CopyOnWriteArrayList<>();

    @SuppressWarnings({ "unchecked", "rawtypes" })
    public DelosViewDouble() {
        when(view.getContext()).thenReturn((DynamicContext) context);
        when(context.getId()).thenReturn(contextId);
        when(context.allMembers()).thenAnswer(invocation -> Stream.empty());
        doAnswer(invocation -> {
            listeners.add(invocation.getArgument(1));
            return null;
        }).when(view).register(anyString(), any(Consumer.class));
    }

    public View view() {
        return view;
    }

    public Digest contextId() {
        return contextId;
    }

    /** Deliver a view change with this identifier to every registered listener, on the calling thread. */
    public void deliver(Digest diadem) {
        var change = new ViewChange(context, diadem, List.of(), List.of());
        listeners.forEach(listener -> listener.accept(change));
    }
}
