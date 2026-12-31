package com.github.serezhka.airplay.app.gstreamer.display;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.platform.unix.X11;

import java.awt.Window;

/**
 * Asks the window manager to mark a frame fullscreen so its own bars stay hidden.
 * One request when the picture appears, one when the session ends.
 */
final class X11NetWm {

    private static final int STATE_REMOVE = 0;
    private static final int STATE_ADD = 1;

    static void setFullscreen(Window window, boolean on) {
        if (window == null || !window.isDisplayable()) {
            return;
        }
        long xid = Native.getComponentID(window);
        if (xid == 0) {
            return;
        }
        X11 x11 = X11.INSTANCE;
        X11.Display display = x11.XOpenDisplay(null);
        if (display == null) {
            return;
        }
        try {
            X11.Window target = new X11.Window(xid);
            X11.Atom state = x11.XInternAtom(display, "_NET_WM_STATE", false);
            X11.Atom fullscreen = x11.XInternAtom(display, "_NET_WM_STATE_FULLSCREEN", false);
            X11.XClientMessageEvent message = new X11.XClientMessageEvent();
            message.type = X11.ClientMessage;
            message.serial = new NativeLong(0);
            message.send_event = 1;
            message.display = display;
            message.window = target;
            message.message_type = state;
            message.format = 32;
            message.data = new X11.XClientMessageEvent.Data();
            message.data.l[0] = new NativeLong(on ? STATE_ADD : STATE_REMOVE);
            message.data.l[1] = new NativeLong(fullscreen.longValue());
            message.data.l[2] = new NativeLong(0);
            message.data.l[3] = new NativeLong(1);
            message.data.l[4] = new NativeLong(0);
            message.data.setType(NativeLong[].class);
            message.write();

            X11.XEvent event = new X11.XEvent();
            event.setTypedValue(message);
            NativeLong mask = new NativeLong(X11.SubstructureRedirectMask | X11.SubstructureNotifyMask);
            x11.XSendEvent(display, x11.XDefaultRootWindow(display), 0, mask, event);
            x11.XFlush(display);
        } finally {
            x11.XCloseDisplay(display);
        }
    }

    /** Keep a covering child above a video window the sink has just raised. */
    static void raise(java.awt.Component component) {
        if (component == null || !component.isDisplayable()) {
            return;
        }
        long xid = Native.getComponentID(component);
        if (xid == 0) {
            return;
        }
        // Bind libX11 directly. The platform binding shipped beside an older copy
        // does not always expose this call.
        Pointer display = Xlib.INSTANCE.XOpenDisplay(null);
        if (display == null) {
            return;
        }
        try {
            Xlib.INSTANCE.XRaiseWindow(display, xid);
            Xlib.INSTANCE.XFlush(display);
        } finally {
            Xlib.INSTANCE.XCloseDisplay(display);
        }
    }

    private interface Xlib extends Library {
        Xlib INSTANCE = Native.load("X11", Xlib.class);

        Pointer XOpenDisplay(String name);

        int XRaiseWindow(Pointer display, long window);

        int XFlush(Pointer display);

        int XCloseDisplay(Pointer display);
    }

    private X11NetWm() {
    }
}
