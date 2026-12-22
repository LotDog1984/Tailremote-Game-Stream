package com.tailremote.tv;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Xbox-style controllers on a cable or USB dongle, read directly.
 *
 * Android handles their buttons but usually offers no vibration for them. With the
 * person's permission (Android asks), this talks to the controller itself: input
 * without Android's event queue, and both vibration motors.
 *
 * Speaks the three protocols such controllers use: wired Xbox 360 (most third-party
 * pads in Xbox mode), the Xbox 360 wireless receiver (some dongles act as one), and
 * Xbox One / Series.
 */
final class UsbPads {
    private static final String TAG = "TailRemoteUsbPads";
    private static final String ACTION_PERMISSION = "com.tailremote.tv.USB_PERMISSION";
    private static final int READ_TIMEOUT_MS = 3000;
    /** Sticks at rest wobble slightly; smaller steps than this are not new input. */
    private static final int STICK_STEP = 160;

    interface Listener {
        /** Raw XInput state: button bits, triggers 0..255, axes -32768..32767 with up positive. */
        void onUsbPad(int id, int buttons, int lt, int rt, int lx, int ly, int rx, int ry);

        void onUsbPadGone(int id);
    }

    private final Context context;
    private final UsbManager manager;
    private final Listener listener;
    private final Map<Integer, Pad> pads = new HashMap<>();
    private final Set<String> asked = new HashSet<>();
    private final Map<String, String> outcomes = new ConcurrentHashMap<>();
    private boolean running;

    UsbPads(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context c, Intent intent) {
            final UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device == null) return;
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                asked.remove(device.getDeviceName());
                outcomes.remove(device.getDeviceName());
                for (int i = 0; i < 4; i++) close(device.getDeviceId() * 4 + i);
            } else {
                consider(device);
            }
        }
    };

    /** Starts looking for controllers. Call on the main thread. */
    void start() {
        if (running || manager == null) return;
        running = true;
        final IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(ACTION_PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver, filter);
        for (UsbDevice device : manager.getDeviceList().values()) consider(device);
    }

    /** Asks once more for controllers that were refused before. */
    void retry() {
        if (!running) return;
        asked.clear();
        for (UsbDevice device : manager.getDeviceList().values()) consider(device);
    }

    void stop() {
        if (!running) return;
        running = false;
        context.unregisterReceiver(receiver);
        final Pad[] open;
        synchronized (pads) {
            open = pads.values().toArray(new Pad[0]);
            pads.clear();
        }
        for (Pad pad : open) pad.close();
    }

    /** Vibrates until the next call. False when this is not one of our controllers. */
    boolean rumble(int id, double strong, double weak) {
        final Pad pad;
        synchronized (pads) {
            pad = pads.get(id);
        }
        if (pad == null) return false;
        pad.setRumble(level(strong), level(weak));
        return true;
    }

    private static int level(double value) {
        return (int) Math.max(0, Math.min(255, Math.round(value * 255)));
    }

    enum Kind { XBOX_360, XBOX_360_RECEIVER, XBOX_ONE }

    static Kind kind(int usbClass, int subclass, int protocol) {
        if (usbClass != UsbConstants.USB_CLASS_VENDOR_SPEC) return null;
        if (subclass == 0x5d && protocol == 0x01) return Kind.XBOX_360;
        if (subclass == 0x5d && protocol == 0x81) return Kind.XBOX_360_RECEIVER;
        if (subclass == 0x47 && protocol == 0xd0) return Kind.XBOX_ONE;
        return null;
    }

    private static Kind kind(UsbInterface face) {
        return kind(face.getInterfaceClass(), face.getInterfaceSubclass(), face.getInterfaceProtocol());
    }

    /** The interfaces that carry controllers: one, or up to four on a wireless receiver. */
    private static List<UsbInterface> controllerInterfaces(UsbDevice device) {
        final List<UsbInterface> found = new ArrayList<>();
        for (int i = 0; i < device.getInterfaceCount() && found.size() < 4; i++) {
            final UsbInterface face = device.getInterface(i);
            final Kind kind = kind(face);
            if (kind == null || endpoint(face, UsbConstants.USB_DIR_IN) == null
                    || endpoint(face, UsbConstants.USB_DIR_OUT) == null) continue;
            found.add(face);
            if (kind != Kind.XBOX_360_RECEIVER) break;
        }
        return found;
    }

    private static UsbEndpoint endpoint(UsbInterface face, int direction) {
        for (int i = 0; i < face.getEndpointCount(); i++) {
            final UsbEndpoint e = face.getEndpoint(i);
            if (e.getDirection() == direction && e.getType() == UsbConstants.USB_ENDPOINT_XFER_INT) return e;
        }
        return null;
    }

    /** What is plugged in and what became of it, in one line for the diagnostics. */
    String status() {
        if (manager == null) return "no USB support";
        final StringBuilder out = new StringBuilder();
        for (UsbDevice device : manager.getDeviceList().values()) {
            final String outcome = outcomes.get(device.getDeviceName());
            boolean gamepadLike = outcome != null;
            final StringBuilder faces = new StringBuilder();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                final UsbInterface face = device.getInterface(i);
                final int type = face.getInterfaceClass();
                gamepadLike |= type == UsbConstants.USB_CLASS_VENDOR_SPEC || type == UsbConstants.USB_CLASS_HID;
                if (i < 4) faces.append(String.format(Locale.ROOT, " %02x/%02x/%02x",
                        type, face.getInterfaceSubclass(), face.getInterfaceProtocol()));
            }
            if (!gamepadLike) continue;
            if (out.length() > 0) out.append("; ");
            out.append(String.format(Locale.ROOT, "%04x:%04x", device.getVendorId(), device.getProductId()))
                    .append(faces).append(' ').append(outcome == null ? "not a known controller" : outcome);
        }
        return out.length() == 0 ? "no controller on USB" : out.toString();
    }

    private void consider(UsbDevice device) {
        if (!running) return;
        final List<UsbInterface> faces = controllerInterfaces(device);
        if (faces.isEmpty()) return;
        final String name = device.getDeviceName();
        if (!manager.hasPermission(device)) {
            // Asked once per plug-in; after a "no", Android's own handling stays in use.
            if (!asked.add(name)) {
                outcomes.put(name, "permission not given");
                return;
            }
            outcomes.put(name, "asking for permission");
            final Intent intent = new Intent(ACTION_PERMISSION).setPackage(context.getPackageName());
            final int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            try {
                manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags));
            } catch (RuntimeException e) {
                Log.w(TAG, "requestPermission", e);
                outcomes.put(name, "could not ask: " + e.getMessage());
            }
            return;
        }
        for (int i = 0; i < faces.size(); i++) open(device, faces.get(i), device.getDeviceId() * 4 + i);
    }

    private void open(UsbDevice device, UsbInterface face, int id) {
        synchronized (pads) {
            if (pads.containsKey(id)) return;
        }
        final String name = device.getDeviceName();
        final UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) {
            outcomes.put(name, "could not be opened");
            return;
        }
        if (!connection.claimInterface(face, true)) {
            Log.w(TAG, "could not claim " + name);
            outcomes.put(name, "in use by another app");
            connection.close();
            return;
        }
        outcomes.put(name, "connected directly");
        final Pad pad = new Pad(id, device, kind(face), connection, face);
        synchronized (pads) {
            pads.put(id, pad);
        }
        pad.start();
    }

    private void close(int id) {
        final Pad pad;
        synchronized (pads) {
            pad = pads.remove(id);
        }
        if (pad != null) pad.close();
    }

    private final class Pad {
        final int id;
        private final Kind kind;
        private final boolean microsoft;
        private final UsbDeviceConnection connection;
        private final UsbInterface face;
        private final UsbEndpoint in;
        private final UsbEndpoint out;
        private final Object motorLock = new Object();
        private volatile boolean closed;
        private int strong;
        private int weak;
        private boolean motorsChanged;
        private Thread reader;
        private Thread motors;
        private int[] last;
        private boolean announced;
        /** The Xbox One guide button comes in a message of its own. */
        private int guide;
        private final AtomicInteger sequence = new AtomicInteger();

        Pad(int id, UsbDevice device, Kind kind, UsbDeviceConnection connection, UsbInterface face) {
            this.id = id;
            this.kind = kind;
            this.connection = connection;
            this.face = face;
            in = endpoint(face, UsbConstants.USB_DIR_IN);
            out = endpoint(face, UsbConstants.USB_DIR_OUT);
            microsoft = device.getVendorId() == 0x045e;
        }

        void start() {
            reader = new Thread(this::read, "tailremote-usb-pad");
            motors = new Thread(this::driveMotors, "tailremote-usb-rumble");
            reader.start();
            motors.start();
        }

        private void read() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
            greet();
            final byte[] buffer = new byte[Math.max(64, in.getMaxPacketSize())];
            int failures = 0;
            while (!closed) {
                final long started = SystemClock.uptimeMillis();
                final int size = connection.bulkTransfer(in, buffer, buffer.length, READ_TIMEOUT_MS);
                if (closed) break;
                if (size > 0) {
                    failures = 0;
                    received(buffer, size);
                } else if (size < 0 && SystemClock.uptimeMillis() - started < READ_TIMEOUT_MS / 2) {
                    // Not a timeout but an error: unplugged, or the dongle lost the pad for a moment.
                    if (++failures > 50) break;
                    SystemClock.sleep(20);
                }
            }
            final boolean replaced;
            synchronized (pads) {
                final Pad current = pads.get(id);
                replaced = current != null && current != this;
            }
            if (replaced) return;
            listener.onUsbPadGone(id);
            if (!closed) UsbPads.this.close(id);
        }

        private void greet() {
            switch (kind) {
                case XBOX_360:
                    // Some third-party pads only start sending after this request; others ignore it.
                    connection.controlTransfer(0xc1, 0x01, 0x0100, face.getId(), new byte[20], 20, 200);
                    // Light up the first player's ring segment instead of the "searching" blink.
                    write(new byte[]{0x01, 0x03, 0x06});
                    break;
                case XBOX_360_RECEIVER:
                    // "Is a controller connected?"
                    write(new byte[]{0x08, 0x00, 0x0f, (byte) 0xc0, 0, 0, 0, 0, 0, 0, 0, 0});
                    break;
                case XBOX_ONE:
                    write(new byte[]{0x05, 0x20, next(), 0x01, 0x00}); // power on
                    if (microsoft) write(new byte[]{0x05, 0x20, next(), 0x0f, 0x06}); // Series pads over cable
                    write(new byte[]{0x0a, 0x20, next(), 0x03, 0x00, 0x01, 0x14}); // light on
                    write(new byte[]{0x06, 0x20, next(), 0x02, 0x01, 0x00}); // no further sign-in
                    break;
            }
        }

        private byte next() {
            // 1..255: controllers ignore number 0.
            return (byte) (sequence.getAndIncrement() % 255 + 1);
        }

        private void received(byte[] b, int size) {
            switch (kind) {
                case XBOX_360:
                    if (size >= 14 && b[0] == 0x00) report(parse(b, 0));
                    break;
                case XBOX_360_RECEIVER:
                    if (size >= 2 && b[0] == 0x08) {
                        if ((b[1] & 0x80) == 0) {
                            last = null;
                            if (announced) listener.onUsbPadGone(id);
                            announced = false;
                        } else {
                            write(new byte[]{0x00, 0x00, 0x08, 0x46, 0, 0, 0, 0, 0, 0, 0, 0}); // light: player 1
                        }
                    } else if (size >= 18 && b[0] == 0x00 && b[1] == 0x01) {
                        report(parse(b, 4));
                    }
                    break;
                case XBOX_ONE:
                    if (b[0] == 0x07 && size >= 5) {
                        if (b[1] == 0x30) {
                            // Repeats until it is acknowledged.
                            write(new byte[]{0x01, 0x20, b[2], 0x09, 0x00, 0x07, 0x20, 0x02, 0, 0, 0, 0, 0});
                        }
                        guide = (b[4] & 0x03) != 0 ? 0x0400 : 0;
                        final int[] now = last == null ? new int[7] : last.clone();
                        now[0] = (now[0] & ~0x0400) | guide;
                        report(now);
                    } else if (b[0] == 0x20 && size >= 18) {
                        final int[] now = parseOne(b);
                        now[0] |= guide;
                        report(now);
                    }
                    break;
            }
        }

        private void report(int[] now) {
            if (last != null && !differs(last, now)) return;
            last = now;
            announced = true;
            listener.onUsbPad(id, now[0], now[1], now[2], now[3], now[4], now[5], now[6]);
        }

        void setRumble(int strongLevel, int weakLevel) {
            synchronized (motorLock) {
                if (strong == strongLevel && weak == weakLevel) return;
                strong = strongLevel;
                weak = weakLevel;
                motorsChanged = true;
                motorLock.notifyAll();
            }
        }

        private void driveMotors() {
            while (true) {
                final int left;
                final int right;
                synchronized (motorLock) {
                    while (!motorsChanged && !closed) {
                        try {
                            motorLock.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (closed) return;
                    motorsChanged = false;
                    left = strong;
                    right = weak;
                }
                write(rumblePacket(left, right));
            }
        }

        private byte[] rumblePacket(int left, int right) {
            switch (kind) {
                case XBOX_360_RECEIVER:
                    return new byte[]{0x00, 0x01, 0x0f, (byte) 0xc0, 0x00, (byte) left, (byte) right, 0, 0, 0, 0, 0};
                case XBOX_ONE:
                    return new byte[]{0x09, 0x00, next(), 0x09, 0x00, 0x0f, 0x00, 0x00,
                            (byte) (left * 100 / 255), (byte) (right * 100 / 255), (byte) 0xff, 0x00, (byte) 0xff};
                default:
                    return new byte[]{0x00, 0x08, 0x00, (byte) left, (byte) right, 0x00, 0x00, 0x00};
            }
        }

        private void write(byte[] packet) {
            connection.bulkTransfer(out, packet, packet.length, 100);
        }

        void close() {
            if (closed) return;
            closed = true;
            synchronized (motorLock) {
                motorLock.notifyAll();
            }
            // Finish off the main thread: the reader may be waiting for the controller.
            new Thread(() -> {
                write(rumblePacket(0, 0));
                connection.releaseInterface(face);
                try {
                    if (reader != Thread.currentThread()) reader.join(READ_TIMEOUT_MS + 500);
                    motors.join(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                connection.close();
            }, "tailremote-usb-close").start();
        }
    }

    private static int s16(byte[] b, int at) {
        return (short) ((b[at] & 0xff) | (b[at + 1] << 8));
    }

    /** Buttons (already XInput's bits), both triggers, then both sticks. */
    static int[] parse(byte[] b, int at) {
        return new int[]{(b[at + 2] & 0xff) | ((b[at + 3] & 0xff) << 8), b[at + 4] & 0xff, b[at + 5] & 0xff,
                s16(b, at + 6), s16(b, at + 8), s16(b, at + 10), s16(b, at + 12)};
    }

    // Xbox One button bits 0..15 (from the third on) as XInput's; the first two mean nothing.
    private static final int[] ONE_BUTTONS = {
            0, 0, 0x0010, 0x0020, 0x1000, 0x2000, 0x4000, 0x8000,
            0x0001, 0x0002, 0x0004, 0x0008, 0x0100, 0x0200, 0x0040, 0x0080,
    };

    /** The same from an Xbox One report, whose triggers have 10 bits. */
    static int[] parseOne(byte[] b) {
        final int raw = (b[4] & 0xff) | ((b[5] & 0xff) << 8);
        int buttons = 0;
        for (int i = 0; i < 16; i++) {
            if ((raw & (1 << i)) != 0) buttons |= ONE_BUTTONS[i];
        }
        final int lt = Math.min(1023, s16(b, 6) & 0xffff) >> 2;
        final int rt = Math.min(1023, s16(b, 8) & 0xffff) >> 2;
        return new int[]{buttons, lt, rt, s16(b, 10), s16(b, 12), s16(b, 14), s16(b, 16)};
    }

    static boolean differs(int[] a, int[] b) {
        if (a[0] != b[0] || a[1] != b[1] || a[2] != b[2]) return true;
        for (int i = 3; i < 7; i++) {
            if (Math.abs(a[i] - b[i]) >= STICK_STEP) return true;
        }
        return false;
    }
}
