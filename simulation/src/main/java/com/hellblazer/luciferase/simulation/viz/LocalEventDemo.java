// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Kind;
import com.hellblazer.luciferase.simulation.animals.local.LocalWorld;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.primeMover.api.SimulationException;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Random;

/**
 * Opt-in, single-region event viewer. The Swing dispatch thread owns the world and playback.
 * Rendering only reads completed frames. The camera and the in-memory bookmark are local to the window.
 */
public final class LocalEventDemo implements AutoCloseable {
    private static final int HALF = 128;
    private static final Color PREY = new Color(0x61E8D4);
    private static final Color HUNTER = new Color(0xFF9864);
    private static final Color MUTED = new Color(0x97ACC4);
    private static final long MILLIS = 1_000_000; // nanoseconds per simulation millisecond
    private final Clock clock;
    private LocalWorld world;
    private LocalWorld.Frame frame;
    private long last, owed;
    private int speed = 1;
    private boolean paused;
    private byte[] bookmark;
    private long savedTime;
    private double yaw = 0.55, pitch = 0.36, zoom = 1;
    private final HashMap<Long, Vec3> previous = new HashMap<>();

    LocalEventDemo(Clock clock) {
        this.clock = clock;
        var grid = new Grid(new Vec3(-HALF, -HALF, -HALF), 2 * HALF, 4);
        var random = new Random(42);
        world = new LocalWorld(grid, 42, Ecology.DEFAULT, Behaviour.demo());
        world.setTracing(false);
        for (int id = 1; id <= 54; id++) {
            var point = new Vec3(random.nextDouble(-HALF, HALF), random.nextDouble(-HALF, HALF),
                                 random.nextDouble(-HALF, HALF));
            world.add(id, id <= 6 ? Kind.HUNTER : Kind.PREY, point, 1 + random.nextInt(50));
        }
        frame = world.frame();
        last = clock.nanoTime();
    }

    LocalWorld.Frame frame() {
        return frame;
    }

    private void accrue() {
        long now = clock.nanoTime();
        if (!paused) {
            owed += (now - last) * speed;
        }
        last = now;
    }

    /** Limit work per dispatch. Keep the backlog, including fractional milliseconds, across callbacks. */
    void advance() throws SimulationException {
        accrue();
        if (paused || owed < MILLIS) {
            return;
        }
        long delta = Math.min(50L * speed, owed / MILLIS);
        world.runThrough(frame.time() + delta);
        owed -= delta * MILLIS;
        previous.clear();
        frame.agents().forEach(a -> previous.put(a.id(), a.position()));
        frame = world.frame();
    }

    void control(int key) throws IOException {
        accrue();
        switch (key) {
            case KeyEvent.VK_SPACE -> paused = !paused;
            case KeyEvent.VK_UP -> speed = Math.min(4, speed * 2);
            case KeyEvent.VK_DOWN -> speed = Math.max(1, speed / 2);
            case KeyEvent.VK_R -> {
                yaw = 0.55;
                pitch = 0.36;
                zoom = 1;
            }
            case KeyEvent.VK_S -> {
                bookmark = world.save();
                savedTime = frame.time();
            }
            case KeyEvent.VK_L -> {
                if (bookmark != null) {
                    var restored = LocalWorld.load(bookmark);
                    restored.setTracing(false);
                    world.close();
                    world = restored;
                    frame = world.frame();
                    previous.clear();
                    owed = 0;
                    last = clock.nanoTime();
                }
            }
        }
    }

    void orbit(double dx, double dy) {
        yaw += dx * 0.008;
        pitch = Math.clamp(pitch + dy * 0.008, -1.5, 1.5);
    }

    private record Point3(double x, double y, double depth) {}
    private record Marker(Kind kind, Point3 point, Point3 from) {}

    private Point3 project(Vec3 p) {
        double across = p.x() * Math.cos(yaw) - p.z() * Math.sin(yaw);
        double front = p.x() * Math.sin(yaw) + p.z() * Math.cos(yaw);
        return new Point3(across, front * Math.sin(pitch) - p.y() * Math.cos(pitch),
                          front * Math.cos(pitch) + p.y() * Math.sin(pitch));
    }

    private void edge(Graphics2D g, Vec3 start, Vec3 end) {
        var a = project(start);
        var b = project(end);
        g.draw(new Line2D.Double(a.x(), a.y(), b.x(), b.y()));
    }

    private void habitat(Graphics2D g) {
        for (int i = -HALF; i <= HALF; i += HALF / 4) {
            g.setColor(new Color(0x1F354A));
            edge(g, new Vec3(i, -HALF, -HALF), new Vec3(i, -HALF, HALF));
            edge(g, new Vec3(-HALF, -HALF, i), new Vec3(HALF, -HALF, i));
            if (Math.abs(i) == HALF) {
                g.setColor(new Color(0x365067));
                edge(g, new Vec3(i, HALF, -HALF), new Vec3(i, HALF, HALF));
                edge(g, new Vec3(-HALF, HALF, i), new Vec3(HALF, HALF, i));
                for (int z : new int[]{ -HALF, HALF }) {
                    edge(g, new Vec3(i, -HALF, z), new Vec3(i, HALF, z));
                }
            }
        }
    }

    private static void drawMarker(Graphics2D g, Marker marker) {
        var p = marker.point();
        boolean hunter = marker.kind() == Kind.HUNTER;
        var transform = g.getTransform();
        g.translate(p.x(), p.y());
        g.rotate(Math.atan2(p.y() - marker.from().y(), p.x() - marker.from().x()));
        double size = (hunter ? 1.55 : 1) * (1 + p.depth() / 700);
        g.scale(size, size);
        var color = hunter ? HUNTER : PREY;
        g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 32));
        g.fillOval(-9, -7, 17, 14);
        var body = new Path2D.Double();
        body.moveTo(7, 0);
        body.quadTo(1, -5, -5, -1);
        body.lineTo(-9, -3);
        body.lineTo(-8, 0);
        body.lineTo(-9, 3);
        body.lineTo(-5, 1);
        body.quadTo(1, 5, 7, 0);
        g.setColor(color);
        g.fill(body);
        g.setColor(new Color(0x0D2438));
        g.fillOval(2, -1, 2, 2);
        g.setTransform(transform);
    }

    void render(Graphics2D g, int width, int height) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setPaint(new GradientPaint(0, 0, new Color(0x132639), 0, height, new Color(0x060D19)));
        g.fillRect(0, 0, width, height);
        var scene = (Graphics2D) g.create();
        scene.clipRect(0, 60, width, height - 108);
        scene.translate(width / 2.0, height / 2.0 + 6);
        double scale = zoom * Math.min(width, height - 108) / (3.6 * HALF);
        scene.scale(scale, scale);
        habitat(scene);
        int hunters = 0;
        var markers = new ArrayList<Marker>();
        for (var a : frame.agents()) {
            if (a.kind() == Kind.HUNTER) {
                hunters++;
            }
            markers.add(new Marker(a.kind(), project(a.position()), project(previous.getOrDefault(a.id(), a.position()))));
        }
        markers.sort(Comparator.comparingDouble(m -> m.point().depth()));
        markers.forEach(m -> drawMarker(scene, m));
        scene.dispose();

        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
        g.setColor(Color.WHITE);
        g.drawString("Local events", 24, 34);
        g.setColor(PREY);
        g.drawString((markers.size() - hunters) + " prey", 164, 34);
        g.setColor(HUNTER);
        g.drawString(hunters + " hunters", 254, 34);
        g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        g.setColor(MUTED);
        g.drawString(frame.births() + " births   " + frame.meals() + " meals", 380, 34);
        String status = frame.time() + " ms   " + (paused ? "Paused" : speed + "x") + "   Lag " + owed / MILLIS + " ms";
        g.setColor(Color.WHITE);
        g.drawString(status, width - g.getFontMetrics().stringWidth(status) - 24, 34);
        g.setColor(MUTED);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        g.drawString("Drag to orbit    Wheel to zoom    R reset view    Space pause    ↑ ↓ speed    S bookmark    L restore",
                     24, height - 22);
        if (bookmark != null) {
            g.setColor(PREY);
            g.drawString("Saved at " + savedTime + " ms", width - 186, height - 22);
        }
    }

    private void show() {
        var window = new JFrame("Luciferase  /  Local events");
        var canvas = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                render((Graphics2D) g, getWidth(), getHeight());
            }
        };
        var mouse = new MouseAdapter() {
            private Point anchor;
            @Override public void mousePressed(MouseEvent e) { anchor = e.getPoint(); }
            @Override public void mouseDragged(MouseEvent e) {
                orbit(e.getX() - anchor.x, e.getY() - anchor.y);
                anchor = e.getPoint();
                canvas.repaint();
            }
            @Override public void mouseWheelMoved(MouseWheelEvent e) {
                zoom = Math.clamp(zoom * Math.pow(0.9, e.getPreciseWheelRotation()), 0.5, 5);
                canvas.repaint();
            }
        };
        canvas.addMouseListener(mouse);
        canvas.addMouseMotionListener(mouse);
        canvas.addMouseWheelListener(mouse);
        canvas.setFocusable(true);
        canvas.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                try {
                    control(e.getKeyCode());
                    canvas.repaint();
                } catch (IOException ex) {
                    JOptionPane.showMessageDialog(window, ex.getMessage(), "Bookmark failed", JOptionPane.ERROR_MESSAGE);
                }
            }
        });
        var timer = new Timer(16, e -> {
            try {
                advance();
                if (!paused) {
                    canvas.repaint();
                }
            } catch (SimulationException | RuntimeException ex) {
                ((Timer) e.getSource()).stop();
                window.dispose();
                throw new IllegalStateException("Local event playback stopped", ex);
            }
        });
        window.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) {
                timer.stop();
                close();
            }
        });
        window.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        window.setContentPane(canvas);
        window.setMinimumSize(new Dimension(900, 550));
        window.setSize(1080, 820);
        window.setLocationRelativeTo(null);
        window.setVisible(true);
        canvas.requestFocusInWindow();
        last = clock.nanoTime();
        timer.start();
    }

    @Override public void close() {
        world.close();
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new LocalEventDemo(Clock.system()).show());
    }
}
