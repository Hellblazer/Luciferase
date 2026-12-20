/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * {@link BubbleExchange} for bubbles in one process: a mailbox of each kind per leaf key. Single-threaded, like
 * the tick that uses it. No clock, no expiry and no capacity: a mailbox holds what was sent to it until
 * {@link #clear()}.
 * <p>
 * {@link #setDeliveryShuffle} makes every read return its messages in a seeded random order, which shows that
 * nothing downstream depends on the order of arrival. For tests.
 *
 * @author hal.hildebrand
 */
public final class InProcessBubbleExchange implements BubbleExchange {

    private final Map<TetreeKey<?>, List<Advert>>     adverts = new HashMap<>();
    private final Map<TetreeKey<?>, List<GhostBatch>> batches = new HashMap<>();
    private Random deliveryShuffle;

    /** Makes each read return its messages shuffled with {@code shuffle}; null restores arrival order. For tests. */
    public void setDeliveryShuffle(Random shuffle) {
        this.deliveryShuffle = shuffle;
    }

    @Override
    public void send(TetreeKey<?> to, Advert advert) {
        adverts.computeIfAbsent(to, k -> new ArrayList<>()).add(advert);
    }

    @Override
    public void send(TetreeKey<?> to, GhostBatch batch) {
        batches.computeIfAbsent(to, k -> new ArrayList<>()).add(batch);
    }

    @Override
    public List<Advert> adverts(TetreeKey<?> to) {
        return read(adverts.get(to));
    }

    @Override
    public List<GhostBatch> batches(TetreeKey<?> to) {
        return read(batches.get(to));
    }

    @Override
    public void clear() {
        adverts.clear();
        batches.clear();
    }

    private <T> List<T> read(List<T> mailbox) {
        if (mailbox == null) {
            return List.of();
        }
        var copy = new ArrayList<>(mailbox);
        if (deliveryShuffle != null) {
            Collections.shuffle(copy, deliveryShuffle);
        }
        return copy;
    }
}
