/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.tetree;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Lazy streams of the keys of spatial ranges: each key is made when it is read. {@link #stream} holds only the walk of
 * its range, so its memory does not grow with the range. {@link #streamMultiple} also keeps every key it has given, to
 * give each once, so its memory grows with the number of keys read.
 *
 * @author hal.hildebrand
 */
public class LazySFCRangeStream {
    
    /**
     * The keys of a range, one at a time: those of {@link RangeHandle#stream()}.
     *
     * @param range The range to stream
     * @return A lazy stream of TetreeKeys
     */
    public static Stream<TetreeKey<? extends TetreeKey<?>>> stream(RangeHandle range) {
        return range.stream();
    }

    /**
     * The keys of several ranges, each key once, as when the ranges are the parts of {@link RangeHandle#split}. Read
     * sequentially, a key is taken from its range when it is read. A parallel stream takes keys ahead of their use, in
     * batches, to share them among threads: 1024 at first, more for each batch after. The stream keeps the keys it has
     * taken, to know them again.
     *
     * @param ranges The ranges to stream
     * @return A lazy stream of TetreeKeys from all ranges
     */
    public static Stream<TetreeKey<? extends TetreeKey<?>>> streamMultiple(Stream<RangeHandle> ranges) {
        return StreamSupport.stream(new JoinedRanges(ranges.iterator()), ranges.isParallel()).onClose(ranges::close);
    }

    /**
     * The ranges one after another, each key once. A spliterator of its own, because a stream of {@code flatMap}ped
     * streams holds a whole range at once when it is read one element at a time.
     */
    private static final class JoinedRanges extends Spliterators.AbstractSpliterator<TetreeKey<? extends TetreeKey<?>>> {

        private final Iterator<RangeHandle>                         ranges;
        private final Set<TetreeKey<? extends TetreeKey<?>>>        given = new HashSet<>();
        private       Spliterator<TetreeKey<? extends TetreeKey<?>>> current;
        private       TetreeKey<? extends TetreeKey<?>>             taken;

        private JoinedRanges(Iterator<RangeHandle> ranges) {
            super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.DISTINCT | Spliterator.NONNULL);
            this.ranges = ranges;
        }

        @Override
        public boolean tryAdvance(Consumer<? super TetreeKey<? extends TetreeKey<?>>> action) {
            while (true) {
                if (current == null) {
                    if (!ranges.hasNext()) {
                        return false;
                    }
                    current = stream(ranges.next()).spliterator();
                }
                if (!current.tryAdvance(key -> taken = key)) {
                    current = null;
                } else if (given.add(taken)) {
                    action.accept(taken);
                    return true;
                }
            }
        }
    }
    
    /**
     * The keys of {@link LazyRangeIterator} as a spliterator that splits off batches for parallel use.
     */
    public static class ParallelTetreeRangeSpliterator
    extends Spliterators.AbstractSpliterator<TetreeKey<? extends TetreeKey<?>>> {

        private final LazyRangeIterator keys;

        public ParallelTetreeRangeSpliterator(Tet start, Tet end) {
            this(new LazyRangeIterator(start, end));
        }

        private ParallelTetreeRangeSpliterator(LazyRangeIterator keys) {
            super(keys.estimateSize(), Spliterator.ORDERED | Spliterator.DISTINCT | Spliterator.NONNULL);
            this.keys = keys;
        }

        @Override
        public boolean tryAdvance(Consumer<? super TetreeKey<? extends TetreeKey<?>>> action) {
            if (!keys.hasNext()) {
                return false;
            }
            action.accept(keys.next());
            return true;
        }
    }
}
