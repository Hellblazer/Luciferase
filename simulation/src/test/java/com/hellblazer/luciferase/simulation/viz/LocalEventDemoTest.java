// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.Arrays;

import static java.awt.event.KeyEvent.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalEventDemoTest {
    // Crop away the status text so only the habitat can contribute species colours.
    private static int[] habitat(LocalEventDemo demo) {
        var image = new BufferedImage(960, 720, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            demo.render(g, 960, 720);
        } finally {
            g.dispose();
        }
        return image.getRGB(0, 60, 960, 610, null, 0, 960);
    }

    @Test void cameraChangesTheImageWithoutChangingTheCompletedInstant() throws Exception {
        var clock = new TestClock(0);
        try (var demo = new LocalEventDemo(clock)) {
            clock.advance(47);
            demo.advance();
            var before = demo.frame();
            var image = habitat(demo);
            assertTrue(Arrays.stream(image).anyMatch(rgb -> rgb == 0xFF61E8D4), "no prey");
            assertTrue(Arrays.stream(image).anyMatch(rgb -> rgb == 0xFFFF9864), "no hunters");
            demo.orbit(75, 30);
            assertFalse(Arrays.equals(image, habitat(demo)));
            assertSame(before, demo.frame());
            demo.control(VK_R);
            assertArrayEquals(image, habitat(demo));
        }
    }

    @Test void stalledPlaybackCatchesUpToTheSameAnimalsAndBookmarkReplays() throws Exception {
        var clock = new TestClock(0);
        try (var demo = new LocalEventDemo(clock)) {
            clock.advance(25);
            demo.advance();
            var saved = demo.frame();
            demo.control(VK_S);
            clock.advance(120);
            demo.advance();
            assertEquals(75, demo.frame().time());
            demo.advance();
            demo.advance();
            var future = demo.frame();
            assertEquals(145, future.time());
            assertNotEquals(saved.agents(), future.agents());

            demo.control(VK_SPACE);
            clock.advance(1_000);
            demo.advance();
            assertSame(future, demo.frame());
            demo.control(VK_L);
            assertEquals(saved, demo.frame());
            demo.orbit(-30, 20);
            demo.control(VK_UP);
            demo.control(VK_SPACE);
            for (int i = 0; i < 6; i++) {
                clock.advance(10);
                demo.advance();
            }
            assertEquals(future, demo.frame());
        }
    }
}
