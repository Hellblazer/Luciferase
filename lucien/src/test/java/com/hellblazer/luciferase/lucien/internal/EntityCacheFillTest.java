package com.hellblazer.luciferase.lucien.internal;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A write through the entity manager takes no index lock, so it can land between a reader's read and its cache fill.
 *
 * @author hal.hildebrand
 */
class EntityCacheFillTest {

    @Test
    void aFillOvertakenByAWriteIsDropped() {
        var cache = new EntityCache<LongEntityID>(10);
        var version = new AtomicLong(7);
        var id = new LongEntityID(1);
        var readAt = version.get();
        // the write, after the read: it counts its change, then evicts, and there is nothing to evict yet
        version.incrementAndGet();
        cache.remove(id);

        cache.putUnlessChanged(id, new Point3f(1, 2, 3), null, version::get, readAt);

        assertNull(cache.getPosition(id));
    }

    @Test
    void aFillNothingOvertookIsKept() {
        var cache = new EntityCache<LongEntityID>(10);
        var version = new AtomicLong(7);
        var id = new LongEntityID(1);

        cache.putUnlessChanged(id, new Point3f(1, 2, 3), null, version::get, version.get());

        assertEquals(new Point3f(1, 2, 3), cache.getPosition(id));
    }
}
