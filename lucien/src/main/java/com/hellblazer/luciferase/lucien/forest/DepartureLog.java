/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.forest;

/**
 * The departures of a forest: a note for every entity a mover has copied from one tree into another, written before it
 * is taken out of the first. A query that reads the trees one at a time takes the last note before it lists them, and
 * reads the notes written since to learn which trees an entity it has not seen may have gone to ({@code Forest
 * .askTrees}).
 * <p>
 * The notes are a linked list, and the log keeps only its tail. A query holds the note that was the tail when it began,
 * and so every later one, until it returns; nothing is trimmed, and a note no query holds is garbage. Writing a note
 * takes the log's monitor, which is a leaf: nothing is called under it. Reading takes no lock.
 * <p>
 * What bounds its memory: the notes link forward only, so what can be reached is the tail and, for each query still
 * running, the notes from the one it began with to the tail. With no query running that is one note. A running query
 * keeps a note (the entity's id and the two tree names) for every move made since it began, so the log grows with the
 * moves made during the longest query, and a query that never returns keeps every later one.
 *
 * @author hal.hildebrand
 */
final class DepartureLog<ID> {

    /** One departure. {@code seq} grows by one from note to note; the first note, of no entity, is 0. */
    static final class Note<ID> {
        final long   seq;
        final ID     id;
        final String from;
        final String to;
        volatile Note<ID> next;

        private Note(long seq, ID id, String from, String to) {
            this.seq = seq;
            this.id = id;
            this.from = from;
            this.to = to;
        }
    }

    private volatile Note<ID> tail = new Note<>(0, null, null, null);

    /** Note that {@code id} has been copied from tree {@code from} into tree {@code to}, and is leaving the first. */
    synchronized void add(ID id, String from, String to) {
        var last = tail;
        var note = new Note<>(last.seq + 1, id, from, to);
        last.next = note;
        tail = note;
    }

    /** The last note written. */
    Note<ID> tail() {
        return tail;
    }
}
