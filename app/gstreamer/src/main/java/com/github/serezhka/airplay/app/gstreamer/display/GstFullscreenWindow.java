package com.github.serezhka.airplay.app.gstreamer.display;

import com.github.serezhka.airplay.app.common.support.PlayerWindowDefaults;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.image.BufferedImage;

/**
 * One frame for mirror and streamed video.
 * <p>
 * Both pictures stay in the frame. A switch raises the layer that should be seen.
 * The frame is not hidden or replaced between pictures — that flashes the desktop
 * and lets a sink open a second window. {@code airplay.fullscreen=false} keeps this
 * same frame, decorated and resizable, instead of exclusive fullscreen.
 */
public final class GstFullscreenWindow {

    /** Under the current picture. The sink draws here without being seen. */
    public static final int LAYER_UNDER = 1;
    /** The picture the viewer sees, unless a hold is covering it. */
    public static final int LAYER_FRONT = 2;
    /** Frozen frame held over a retarget so the canvas can go black underneath. */
    public static final int LAYER_HOLD = 3;

    private static JFrame host;
    private static JLayeredPane stage;
    private static StillCanvas still;
    private static boolean revealed;
    private static boolean correcting;
    /** Exclusive fullscreen. Set before the frame is created. */
    private static boolean exclusive = true;

    /**
     * Exclusive fullscreen, or a decorated resizable window.
     * Must be set before {@link #host()} creates the frame.
     */
    public static synchronized void preferExclusive(boolean exclusiveFullscreen) {
        exclusive = exclusiveFullscreen;
    }

    /** One frame for mirror and streamed video. */
    public static synchronized JFrame host() {
        if (host == null) {
            JFrame window = new JFrame("JavaAirPlay");
            window.setUndecorated(exclusive);
            window.setAlwaysOnTop(exclusive);
            window.setResizable(!exclusive);
            window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            window.getContentPane().setBackground(Color.BLACK);
            window.getContentPane().setLayout(new BorderLayout());
            JLayeredPane pane = new JLayeredPane();
            pane.setBackground(Color.BLACK);
            pane.setOpaque(true);
            window.getContentPane().add(pane, BorderLayout.CENTER);
            window.addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    // A sink or the window manager can collapse the frame to 1×1.
                    // That is what makes the sink open a second, windowed picture.
                    enforceScreenBounds();
                    fillAll();
                }
            });
            host = window;
            stage = pane;
        }
        return host;
    }

    /** Draw under the current picture. Does not raise, hide, or re-enter fullscreen. */
    public static void placeUnder(Component content) {
        if (headless()) {
            return;
        }
        onEdt(() -> mount(content, LAYER_UNDER));
    }

    /** Draw as the visible picture. A hold, if up, stays above it. */
    public static void placeFront(Component content) {
        if (headless()) {
            return;
        }
        onEdt(() -> {
            mount(content, LAYER_FRONT);
            lowerOthers(content);
        });
    }

    /**
     * Show {@code content} now. Other pictures stay mounted behind it.
     * One EDT pass so the desktop is never exposed between the two pictures.
     */
    public static void cutTo(Component content) {
        if (headless()) {
            return;
        }
        onEdt(() -> {
            mount(content, LAYER_FRONT);
            lowerOthers(content);
            if (still != null) {
                still.setVisible(false);
            }
            restack();
        });
    }

    /** Cover the frame with the pixels already on screen. */
    public static void holdStill() {
        if (headless()) {
            return;
        }
        onEdt(() -> {
            JFrame window = host();
            if (!window.isShowing()) {
                return;
            }
            ensureStill();
            if (still.isVisible() && still.image != null) {
                return;
            }
            try {
                Point origin = window.getLocationOnScreen();
                BufferedImage shot = new Robot().createScreenCapture(new Rectangle(
                        origin.x, origin.y, window.getWidth(), window.getHeight()));
                still.image = shot;
                still.setVisible(true);
                fill(still);
                restack();
                still.repaint();
                raiseHold();
            } catch (AWTException ignored) {
                // No capture device: the live canvas stays as it is.
            }
        });
    }

    public static void releaseStill() {
        if (headless()) {
            return;
        }
        onEdt(() -> {
            if (still != null) {
                still.setVisible(false);
                if (stage != null) {
                    stage.repaint();
                }
            }
        });
    }

    public static void show(JFrame window) {
        onEdt(() -> revealOnce());
    }

    public static void hide(JFrame window) {
        if (headless()) {
            return;
        }
        onEdt(() -> {
            if (host == null) {
                return;
            }
            leaveFullscreen();
            if (stage != null) {
                stage.removeAll();
            }
            still = null;
            revealed = false;
            host.setVisible(false);
            host.toBack();
        });
    }

    private static boolean headless() {
        return GraphicsEnvironment.isHeadless();
    }

    public static void onEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(action);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Visible toplevel Swing windows. A sink that opens its own frame shows up here. */
    public static int visibleWindowCount() {
        int count = 0;
        for (Window window : Window.getWindows()) {
            if (window.isVisible()) {
                count++;
            }
        }
        return count;
    }

    public static boolean stageFullscreen() {
        if (host == null || !host.isVisible()) {
            return false;
        }
        Rectangle screen = screenBounds();
        return host.getWidth() >= screen.width - 8 && host.getHeight() >= screen.height - 8;
    }

    private static void lowerOthers(Component front) {
        if (stage == null) {
            return;
        }
        for (Component component : stage.getComponents()) {
            if (component != front && component != still) {
                stage.setLayer(component, LAYER_UNDER);
            }
        }
        restack();
    }

    private static void mount(Component content, int layer) {
        host();
        if (content.getParent() != stage) {
            if (content.getParent() != null) {
                content.getParent().remove(content);
            }
            stage.add(content, Integer.valueOf(layer));
        } else {
            stage.setLayer(content, layer);
        }
        if (content instanceof Canvas canvas && content != still) {
            canvas.setIgnoreRepaint(true);
        }
        content.setVisible(true);
        revealOnce();
        fill(content);
        if (!content.isDisplayable()) {
            content.addNotify();
        }
        restack();
        stage.revalidate();
        stage.repaint();
        if (still != null && still.isVisible() && content != still) {
            raiseHold();
        }
    }

    /** Native raise. Safe off the Swing thread; the video sink calls it when it maps. */
    public static void raiseHold() {
        StillCanvas cover = still;
        if (cover == null || !cover.isVisible()) {
            return;
        }
        String os = System.getProperty("os.name", "");
        if (!os.toLowerCase().contains("linux")) {
            return;
        }
        try {
            X11NetWm.raise(cover);
        } catch (Throwable ignored) {
            // The held frame is already in front in the Swing order.
        }
    }

    private static void revealOnce() {
        if (host == null) {
            return;
        }
        // Map the frame once. A later picture must not send the request again:
        // the window manager drops and re-adds the frame, and the desktop shows through.
        if (revealed) {
            return;
        }
        if (!exclusive) {
            host.setSize(PlayerWindowDefaults.WIDTH, PlayerWindowDefaults.HEIGHT);
            host.setLocationRelativeTo(null);
            host.setVisible(true);
            revealed = true;
            fillAll();
            return;
        }
        Rectangle bounds = screenBounds();
        host.setBounds(bounds);
        host.setVisible(true);
        revealed = true;
        // Real fullscreen hides the window manager's bars. Java's exclusive
        // mode on X11 collapses this frame to 1×1, so the request goes straight
        // to the window manager after the frame already has a real size.
        enterFullscreen();
        if (host.getWidth() < 64 || host.getHeight() < 64) {
            correcting = true;
            try {
                host.setBounds(bounds);
            } finally {
                correcting = false;
            }
            enterFullscreen();
        }
        fillAll();
    }

    private static void enterFullscreen() {
        if (!exclusive) {
            return;
        }
        String os = System.getProperty("os.name", "");
        if (os.toLowerCase().contains("linux")) {
            X11NetWm.setFullscreen(host, true);
            return;
        }
        GraphicsDevice screen = defaultScreen();
        if (screen.getFullScreenWindow() != host) {
            try {
                screen.setFullScreenWindow(host);
            } catch (IllegalArgumentException ignored) {
                host.setBounds(screenBounds());
            }
        }
    }

    private static void leaveFullscreen() {
        if (!exclusive || host == null || !host.isDisplayable()) {
            return;
        }
        String os = System.getProperty("os.name", "");
        if (os.toLowerCase().contains("linux")) {
            X11NetWm.setFullscreen(host, false);
            return;
        }
        GraphicsDevice screen = defaultScreen();
        if (screen.getFullScreenWindow() == host) {
            try {
                screen.setFullScreenWindow(null);
            } catch (IllegalArgumentException ignored) {
                // The frame is hidden below either way.
            }
        }
    }

    private static void enforceScreenBounds() {
        if (correcting || host == null || !revealed) {
            return;
        }
        // Ignore ordinary resizes. Only a collapse to a few pixels is the
        // failure that makes a sink open its own window.
        if (host.getWidth() >= 64 && host.getHeight() >= 64) {
            return;
        }
        correcting = true;
        try {
            if (exclusive) {
                host.setBounds(screenBounds());
            } else {
                host.setSize(PlayerWindowDefaults.WIDTH, PlayerWindowDefaults.HEIGHT);
                host.setLocationRelativeTo(null);
            }
        } finally {
            correcting = false;
        }
    }

    private static void ensureStill() {
        host();
        if (still == null) {
            still = new StillCanvas();
            stage.add(still, Integer.valueOf(LAYER_HOLD));
        }
        fill(still);
    }

    private static void restack() {
        if (stage == null) {
            return;
        }
        Component[] components = stage.getComponents();
        java.util.Arrays.sort(components, (a, b) -> Integer.compare(stage.getLayer(b), stage.getLayer(a)));
        for (int i = 0; i < components.length; i++) {
            stage.setComponentZOrder(components[i], i);
        }
    }

    private static void fillAll() {
        if (stage == null) {
            return;
        }
        for (Component component : stage.getComponents()) {
            fill(component);
        }
    }

    private static void fill(Component component) {
        if (stage == null) {
            return;
        }
        int width = stage.getWidth();
        int height = stage.getHeight();
        if (width < 2 || height < 2) {
            Rectangle bounds = screenBounds();
            width = bounds.width;
            height = bounds.height;
        }
        component.setBounds(0, 0, width, height);
    }

    private static Rectangle screenBounds() {
        return defaultScreen().getDefaultConfiguration().getBounds();
    }

    private static GraphicsDevice defaultScreen() {
        return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
    }

    private static final class StillCanvas extends Canvas {
        private Image image;

        private StillCanvas() {
            setBackground(Color.BLACK);
        }

        @Override
        public void update(Graphics graphics) {
            paint(graphics);
        }

        @Override
        public void paint(Graphics graphics) {
            Image frame = image;
            if (frame != null) {
                graphics.drawImage(frame, 0, 0, getWidth(), getHeight(), null);
            } else {
                graphics.setColor(Color.BLACK);
                graphics.fillRect(0, 0, getWidth(), getHeight());
            }
        }
    }

    private GstFullscreenWindow() {
    }
}
