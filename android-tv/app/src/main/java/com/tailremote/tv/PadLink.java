package com.tailremote.tv;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

/**
 * Sends controller state to the PC the moment it changes, from its own
 * high-priority thread: no polling, and nothing waits on the page or on drawing.
 *
 * Packets are the ones web/gamepad.js documents (17 bytes, whole state each
 * time). They travel on a channel that never resends, so each change is repeated
 * once shortly after, and idle controllers are resent as a heartbeat.
 */
final class PadLink {
    static final int SLOTS = 4;
    private static final int REPEAT_MS = 8;
    private static final int HEARTBEAT_MS = 100;

    interface Sender {
        void send(byte[] packet);
    }

    // W3C "standard" button index to XUSB bit; 6 and 7 are the analog triggers.
    private static final int[] XUSB = {
            0x1000, 0x2000, 0x4000, 0x8000, 0x0100, 0x0200, 0, 0,
            0x0020, 0x0010, 0x0040, 0x0080, 0x0001, 0x0002, 0x0004, 0x0008, 0x0400,
    };

    private final Sender sender;
    private final Handler handler;

    // Only touched on the handler thread.
    private final byte[][] state = new byte[SLOTS][];
    private final int[] sequence = new int[SLOTS];
    private boolean open;
    private final Runnable[] repeat = new Runnable[SLOTS];

    PadLink(Sender sender) {
        this.sender = sender;
        final HandlerThread thread = new HandlerThread("tailremote-pads", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper());
        for (int i = 0; i < SLOTS; i++) {
            final int slot = i;
            repeat[i] = () -> send(slot);
        }
    }

    /** Starts (or stops) sending. Stopping unplugs the controllers on the PC first. */
    void setOpen(boolean value) {
        handler.post(() -> {
            if (open == value) return;
            if (!value) {
                for (int i = 0; i < SLOTS; i++) {
                    if (state[i] != null) sendUnplug(i);
                }
            }
            open = value;
            if (value) {
                for (int i = 0; i < SLOTS; i++) send(i);
            }
        });
    }

    void update(int slot, float[] buttons, float[] axes) {
        if (slot < 0 || slot >= SLOTS) return;
        final byte[] next = encode(slot, buttons, axes);
        handler.post(() -> {
            if (java.util.Arrays.equals(state[slot], next)) return;
            state[slot] = next;
            send(slot);
            handler.removeCallbacks(repeat[slot]);
            handler.postDelayed(repeat[slot], REPEAT_MS);
        });
    }

    void remove(int slot) {
        if (slot < 0 || slot >= SLOTS) return;
        handler.post(() -> {
            if (state[slot] == null) return;
            sendUnplug(slot);
            state[slot] = null;
            handler.removeCallbacks(repeat[slot]);
        });
    }

    private void send(int slot) {
        handler.removeCallbacks(repeat[slot]);
        if (!open || state[slot] == null) return;
        sendNumbered(slot, state[slot].clone());
        handler.postDelayed(repeat[slot], HEARTBEAT_MS);
    }

    private void sendUnplug(int slot) {
        if (!open) return;
        final byte[] packet = new byte[17];
        packet[0] = 0x0a;
        packet[1] = (byte) slot;
        sendNumbered(slot, packet);
    }

    private void sendNumbered(int slot, byte[] packet) {
        sequence[slot] = (sequence[slot] + 1) & 0xffff;
        put16(packet, 3, sequence[slot]);
        sender.send(packet);
    }

    private static void put16(byte[] out, int at, int value) {
        out[at] = (byte) value;
        out[at + 1] = (byte) (value >> 8);
    }

    private static int axis(float value) {
        return Math.round(Math.max(-1f, Math.min(1f, value)) * 32767f);
    }

    private static byte trigger(float value) {
        return (byte) Math.round(Math.max(0f, Math.min(1f, value)) * 255f);
    }

    /** The packet for a controller's state, with the sequence number left at zero. */
    static byte[] encode(int slot, float[] buttons, float[] axes) {
        final byte[] out = new byte[17];
        int bits = 0;
        for (int i = 0; i < XUSB.length; i++) {
            if (buttons[i] > 0.5f) bits |= XUSB[i];
        }
        out[0] = 0x0a;
        out[1] = (byte) slot;
        out[2] = 1;
        put16(out, 5, bits);
        out[7] = trigger(buttons[6]);
        out[8] = trigger(buttons[7]);
        // Android's Y axes grow downward; XInput's grow upward.
        put16(out, 9, axis(axes[0]));
        put16(out, 11, axis(-axes[1]));
        put16(out, 13, axis(axes[2]));
        put16(out, 15, axis(-axes[3]));
        return out;
    }
}
