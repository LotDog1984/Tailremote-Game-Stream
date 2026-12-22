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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Xbox-style controllers on a cable or USB dongle, read directly.
 *
 * Android handles their buttons but usually offers no vibration for them. With the
 * person's permission (Android asks), this talks to the controller itself: input
 * without Android's event queue, and both vibration motors.
 *
 * Speaks the wired Xbox 360 protocol, which most third-party pads use in Xbox mode.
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
                close(device.getDeviceId());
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

    private static UsbInterface controllerInterface(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            final UsbInterface face = device.getInterface(i);
            if (face.getInterfaceClass() == UsbConstants.USB_CLASS_VENDOR_SPEC
                    && face.getInterfaceSubclass() == 0x5d && face.getInterfaceProtocol() == 0x01) return face;
        }
        return null;
    }

    private void consider(UsbDevice device) {
        final UsbInterface face = controllerInterface(device);
        if (!running || face == null) return;
        synchronized (pads) {
            if (pads.containsKey(device.getDeviceId())) return;
        }
        if (!manager.hasPermission(device)) {
            // Asked once per plug-in; after a "no", Android's own handling stays in use.
            if (!asked.add(device.getDeviceName())) return;
            final Intent intent = new Intent(ACTION_PERMISSION).setPackage(context.getPackageName());
            final int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags));
            return;
        }
        UsbEndpoint in = null;
        UsbEndpoint out = null;
        for (int i = 0; i < face.getEndpointCount(); i++) {
            final UsbEndpoint e = face.getEndpoint(i);
            if (e.getDirection() == UsbConstants.USB_DIR_IN && in == null) in = e;
            if (e.getDirection() == UsbConstants.USB_DIR_OUT && out == null) out = e;
        }
        if (in == null || out == null) return;
        final UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) return;
        if (!connection.claimInterface(face, true)) {
            Log.w(TAG, "could not claim " + device.getProductName());
            connection.close();
            return;
        }
        final Pad pad = new Pad(device.getDeviceId(), connection, face, in, out);
        synchronized (pads) {
            pads.put(pad.id, pad);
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

        Pad(int id, UsbDeviceConnection connection, UsbInterface face, UsbEndpoint in, UsbEndpoint out) {
            this.id = id;
            this.connection = connection;
            this.face = face;
            this.in = in;
            this.out = out;
        }

        void start() {
            reader = new Thread(this::read, "tailremote-usb-pad");
            motors = new Thread(this::driveMotors, "tailremote-usb-rumble");
            reader.start();
            motors.start();
        }

        private void read() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
            // Some third-party pads only start sending after this request; others ignore it.
            connection.controlTransfer(0xc1, 0x01, 0x0100, face.getId(), new byte[20], 20, 200);
            // Light up the first player's ring segment instead of the "searching" blink.
            write(new byte[]{0x01, 0x03, 0x06});
            final byte[] buffer = new byte[Math.max(32, in.getMaxPacketSize())];
            int failures = 0;
            while (!closed) {
                final long started = SystemClock.uptimeMillis();
                final int size = connection.bulkTransfer(in, buffer, buffer.length, READ_TIMEOUT_MS);
                if (closed) break;
                if (size >= 14 && buffer[0] == 0x00) {
                    failures = 0;
                    report(buffer);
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

        private void report(byte[] b) {
            final int[] now = parse(b);
            if (last != null && !differs(last, now)) return;
            last = now;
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
                final byte[] packet;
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
                    packet = new byte[]{0x00, 0x08, 0x00, (byte) strong, (byte) weak, 0x00, 0x00, 0x00};
                }
                write(packet);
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
                write(new byte[]{0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});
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
    static int[] parse(byte[] b) {
        return new int[]{(b[2] & 0xff) | ((b[3] & 0xff) << 8), b[4] & 0xff, b[5] & 0xff,
                s16(b, 6), s16(b, 8), s16(b, 10), s16(b, 12)};
    }

    static boolean differs(int[] a, int[] b) {
        if (a[0] != b[0] || a[1] != b[1] || a[2] != b[2]) return true;
        for (int i = 3; i < 7; i++) {
            if (Math.abs(a[i] - b[i]) >= STICK_STEP) return true;
        }
        return false;
    }
}
