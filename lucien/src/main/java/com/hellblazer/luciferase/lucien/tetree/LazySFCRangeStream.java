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

import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Lazy streams of the keys of spatial ranges: large ranges are walked without
 * materializing all keys in memory.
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
     * The keys of several ranges, each key once, as when the ranges are the parts of {@link RangeHandle#split}. The
     * stream keeps the keys it has given, to know them again.
     *
     * @param ranges The ranges to stream
     * @return A lazy stream of TetreeKeys from all ranges
     */
    public static Stream<TetreeKey<? extends TetreeKey<?>>> streamMultiple(Stream<RangeHandle> ranges) {
        return ranges.flatMap(LazySFCRangeStream::stream).distinct();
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
