/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which saves of a world on several nodes are kept (RDR-025, "Saving a world"): all of the last 24 hours, the first of
 * each day (UTC) for 30 days, and for good each that a world was stopped with, as before an upgrade.
 * <p>
 * Age is counted back from the newest save and not from now, so the saves of a world that no longer runs stay. The newest
 * {@value #AT_LEAST} stay whatever their age, for the case that a clock was wrong.
 */
public final class SaveRetention {

    static final Duration ALL      = Duration.ofHours(24);
    static final Duration DAILY    = Duration.ofDays(30);
    static final int      AT_LEAST = 12;

    private static final long               DAY    = Duration.ofDays(1).toMillis();
    private static final Comparator<OfMark> BY_AGE = Comparator.comparingLong(OfMark::writtenAt)
                                                                .thenComparing(OfMark::name);

    /**
     * The folder of a save mark.
     *
     * @param writtenAt in milliseconds since 1970, or 0 if that is not known
     * @param last      the world was stopped with it
     * @param save      it is a whole save
     */
    record OfMark(String name, long writtenAt, boolean last, boolean save) {
    }

    private SaveRetention() {
    }

    /**
     * Clears the folder in which the parts of all nodes come together. What did not become a save goes once it is older
     * than 24 hours and there is a newer save.
     *
     * @return the names of the marks that were cleared
     */
    public static List<String> clear(Path saves) throws IOException {
        var marks = new ArrayList<OfMark>();
        for (var folder : ClusterSaveFiles.marks(saves)) {
            marks.add(ofMark(folder));
        }
        var cleared = List.copyOf(outdated(marks));
        for (var name : cleared) {
            ClusterSaveFiles.delete(saves.resolve(name));
        }
        return cleared;
    }

    /**
     * Clears a node's own folder, where it has only its part of each save and cannot know whether that is whole: parts
     * go when they are 24 hours older than the newest. Those of a world that was stopped stay here too.
     *
     * @param writtenAt when the newest part was written
     */
    public static void clearOwn(Path saves, long writtenAt) throws IOException {
        var folders = ClusterSaveFiles.marks(saves);
        // from the oldest, to read no more than what goes
        for (var folder : folders.subList(0, Math.max(0, folders.size() - AT_LEAST))) {
            var mark = ofMark(folder);
            if (mark.last() || mark.writtenAt() == 0) {
                continue;
            }
            if (mark.writtenAt() >= writtenAt - ALL.toMillis()) {
                return;
            }
            ClusterSaveFiles.delete(folder);
        }
    }

    private static OfMark ofMark(Path folder) throws IOException {
        var written = ClusterSaveFiles.written(folder);
        return new OfMark(folder.getFileName().toString(), written.atMillis(), written.last(),
                          ClusterSaveFiles.exists(folder));
    }

    /** The names of those to clear. */
    static Set<String> outdated(Collection<OfMark> marks) {
        var saves = marks.stream().filter(m -> m.save() && m.writtenAt() > 0).sorted(BY_AGE.reversed()).toList();
        var outdated = new TreeSet<String>();
        if (saves.isEmpty()) {
            return outdated;
        }
        var newest = saves.getFirst();
        var kept = new HashSet<>(saves.subList(0, Math.min(AT_LEAST, saves.size())));
        var days = new HashSet<Long>();
        for (var save : saves.reversed()) {
            if (days.add(save.writtenAt() / DAY) && save.writtenAt() >= newest.writtenAt() - DAILY.toMillis()) {
                kept.add(save);
            }
        }
        for (var mark : marks) {
            if (mark.writtenAt() > 0 && mark.writtenAt() < newest.writtenAt() - ALL.toMillis() && !mark.last()
                && !kept.contains(mark)) {
                outdated.add(mark.name());
            }
        }
        return outdated;
    }
}
