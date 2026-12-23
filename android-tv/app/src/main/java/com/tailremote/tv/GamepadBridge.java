package com.tailremote.tv;

import android.app.UiModeManager;
import android.content.Context;
import android.content.res.Configuration;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.webkit.JavascriptInterface;

import java.util.Locale;

/**
 * Reads game controllers natively and hands their state to the viewer page.
 *
 * The page's Gamepad API is not reliable inside a WebView (and is unavailable
 * on plain-HTTP LAN pages), so web/gamepad.js polls window.TailRemoteAndroid
 * instead. State follows the W3C "standard" gamepad layout: 17 buttons
 * (A, B, X, Y, LB, RB, LT, RT, Back, Start, LS, RS, Up, Down, Left, Right,
 * Guide) and 4 axes (left X/Y, right X/Y, down = positive Y).
 */
final class GamepadBridge implements UsbPads.Listener {
    private static final int BUTTONS = 17;
    private static final int MAX_PADS = 4;

    private static final class Pad {
        final int deviceId;
        final int index;
        final float[] buttons = new float[BUTTONS];
        final float[] axes = new float[4];
        boolean dpadFromHat;
        String name = "Controller";
        boolean rumbles;

        Pad(int deviceId, int index) {
            this.deviceId = deviceId;
            this.index = index;
        }
    }

    private final Object lock = new Object();
    private final SparseArray<Pad> pads = new SparseArray<>();

    /** Hooks the activity sets: Select + Start opens the viewer's menu; the page can ask to change PC. */
    interface Listener {
        void onMenuCombo();
        void onChangeHost();

        /** XInput bits of buttons just pressed on a USB controller, which sends no Android key events. */
        void onUsbButtons(int pressed);
    }

    private volatile Listener listener;
    private volatile boolean tv = true;

    /** Remembers whether this device is a TV (Google TV / Android TV) or a phone/tablet. */
    void setContext(Context ctx) {
        UiModeManager ui = (UiModeManager) ctx.getSystemService(Context.UI_MODE_SERVICE);
        tv = ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    private volatile double displayHz;

    void setDisplayHz(double hz) {
        displayHz = hz;
    }

    /** The fastest refresh rate at the screen's own resolution; timing frames in the WebView is unreliable. */
    @JavascriptInterface
    public double displayHz() {
        return displayHz;
    }

    private volatile PadLink link;

    /** Every change also goes straight to this link, which sends it to the PC while a stream runs. */
    void setLink(PadLink l) {
        link = l;
    }

    private void push(Pad pad, long time) {
        final PadLink l = link;
        if (l != null) l.update(pad.index, faces(pad), pad.axes, time);
    }

    /** Which slots are in Nintendo Switch mode: A with B, X with Y. */
    private final boolean[] swapped = new boolean[4];

    /** The buttons as they should reach the PC. */
    private float[] faces(Pad pad) {
        if (!swapped[pad.index]) return pad.buttons;
        final float[] out = pad.buttons.clone();
        for (int i = 0; i < 4; i++) out[i] = pad.buttons[i ^ 1];
        return out;
    }

    @JavascriptInterface
    public void swapFaces(int index, boolean on) {
        synchronized (lock) {
            if (index < 0 || index >= swapped.length || swapped[index] == on) return;
            swapped[index] = on;
            for (int i = 0; i < pads.size(); i++) {
                if (pads.valueAt(i).index == index) push(pads.valueAt(i), android.os.SystemClock.uptimeMillis());
            }
        }
    }

    /** Forgets controllers that were switched off or unplugged. */
    void dropRemoved() {
        synchronized (lock) {
            dropRemovedLocked();
        }
    }

    /** True on a TV; the page then uses the D-pad friendly TV layout. */
    @JavascriptInterface
    public boolean isTv() {
        return tv;
    }

    void setListener(Listener l) {
        listener = l;
    }

    static boolean isGamepad(InputDevice device) {
        if (device == null || device.isVirtual()) return false;
        final int sources = device.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private static boolean fromGamepad(int source) {
        return (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private Pad padFor(InputDevice device) {
        return padFor(device.getId());
    }

    private Pad padFor(int deviceId) {
        Pad pad = pads.get(deviceId);
        if (pad != null) return pad;
        boolean[] used = new boolean[MAX_PADS];
        for (int i = 0; i < pads.size(); i++) used[pads.valueAt(i).index] = true;
        for (int i = 0; i < MAX_PADS; i++) {
            if (!used[i]) {
                pad = new Pad(deviceId, i);
                describe(pad);
                pads.put(deviceId, pad);
                return pad;
            }
        }
        return null;
    }

    private static int buttonFor(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return 0;
            case KeyEvent.KEYCODE_BUTTON_B: return 1;
            case KeyEvent.KEYCODE_BUTTON_X: return 2;
            case KeyEvent.KEYCODE_BUTTON_Y: return 3;
            case KeyEvent.KEYCODE_BUTTON_L1: return 4;
            case KeyEvent.KEYCODE_BUTTON_R1: return 5;
            case KeyEvent.KEYCODE_BUTTON_L2: return 6;
            case KeyEvent.KEYCODE_BUTTON_R2: return 7;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 8;
            case KeyEvent.KEYCODE_BUTTON_START: return 9;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 10;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 11;
            case KeyEvent.KEYCODE_DPAD_UP: return 12;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 13;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 14;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 15;
            case KeyEvent.KEYCODE_BUTTON_MODE: return 16;
            default: return -1;
        }
    }

    /** Returns true when the event came from a controller and was consumed. */
    boolean onKeyEvent(KeyEvent event) {
        if (!fromGamepad(event.getSource()) || !isGamepad(event.getDevice())) return false;
        final int button = buttonFor(event.getKeyCode());
        if (button < 0) return false;
        synchronized (lock) {
            Pad pad = padFor(event.getDevice());
            if (pad == null) return true;
            // When the D-pad also reports as a hat axis, the axis is authoritative.
            if (button >= 12 && button <= 15 && pad.dpadFromHat) return true;
            final boolean down = event.getAction() != KeyEvent.ACTION_UP;
            pad.buttons[button] = down ? 1f : 0f;
            push(pad, event.getEventTime());
            // Select + Start (View + Menu) together opens the viewer's menu, like Back on a remote.
            final boolean combo = down && event.getRepeatCount() == 0 && (button == 8 || button == 9)
                    && pad.buttons[8] > 0f && pad.buttons[9] > 0f;
            if (combo && listener != null) {
                final Listener l = listener;
                l.onMenuCombo();
            }
        }
        return true;
    }

    private static float axis(MotionEvent event, InputDevice device, int axis) {
        final InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
        if (range == null) return 0f;
        final float value = event.getAxisValue(axis);
        return Math.abs(value) > range.getFlat() ? value : 0f;
    }

    private static boolean hasAxis(InputDevice device, int axis, int source) {
        return device.getMotionRange(axis, source) != null;
    }

    /** Returns true when the event came from a controller and was consumed. */
    boolean onMotionEvent(MotionEvent event) {
        if (!fromGamepad(event.getSource()) || event.getAction() != MotionEvent.ACTION_MOVE) return false;
        final InputDevice device = event.getDevice();
        if (!isGamepad(device)) return false;
        final int source = event.getSource();
        synchronized (lock) {
            Pad pad = padFor(device);
            if (pad == null) return true;
            pad.axes[0] = axis(event, device, MotionEvent.AXIS_X);
            pad.axes[1] = axis(event, device, MotionEvent.AXIS_Y);
            // Most controllers put the right stick on Z/RZ; some use RX/RY.
            if (hasAxis(device, MotionEvent.AXIS_Z, source) && hasAxis(device, MotionEvent.AXIS_RZ, source)) {
                pad.axes[2] = axis(event, device, MotionEvent.AXIS_Z);
                pad.axes[3] = axis(event, device, MotionEvent.AXIS_RZ);
            } else {
                pad.axes[2] = axis(event, device, MotionEvent.AXIS_RX);
                pad.axes[3] = axis(event, device, MotionEvent.AXIS_RY);
            }
            final float lt = Math.max(axis(event, device, MotionEvent.AXIS_LTRIGGER), axis(event, device, MotionEvent.AXIS_BRAKE));
            final float rt = Math.max(axis(event, device, MotionEvent.AXIS_RTRIGGER), axis(event, device, MotionEvent.AXIS_GAS));
            if (hasAxis(device, MotionEvent.AXIS_LTRIGGER, source) || hasAxis(device, MotionEvent.AXIS_BRAKE, source)) pad.buttons[6] = lt;
            if (hasAxis(device, MotionEvent.AXIS_RTRIGGER, source) || hasAxis(device, MotionEvent.AXIS_GAS, source)) pad.buttons[7] = rt;
            if (hasAxis(device, MotionEvent.AXIS_HAT_X, source)) {
                pad.dpadFromHat = true;
                final float hx = event.getAxisValue(MotionEvent.AXIS_HAT_X);
                final float hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
                pad.buttons[12] = hy < -0.5f ? 1f : 0f;
                pad.buttons[13] = hy > 0.5f ? 1f : 0f;
                pad.buttons[14] = hx < -0.5f ? 1f : 0f;
                pad.buttons[15] = hx > 0.5f ? 1f : 0f;
            }
            push(pad, event.getEventTime());
        }
        return true;
    }

    private volatile UsbPads usb;

    void setUsb(UsbPads u) {
        usb = u;
    }

    private static int usbKey(int id) {
        return -1 - id;
    }

    // XInput button bit for each button in the W3C order; 0 for the triggers.
    private static final int[] XUSB = {
            0x1000, 0x2000, 0x4000, 0x8000, 0x0100, 0x0200, 0, 0,
            0x0020, 0x0010, 0x0040, 0x0080, 0x0001, 0x0002, 0x0004, 0x0008, 0x0400,
    };

    @Override
    public void onUsbPad(int id, int bits, int lt, int rt, int lx, int ly, int rx, int ry) {
        boolean combo;
        int pressed = 0;
        synchronized (lock) {
            final Pad pad = padFor(usbKey(id));
            if (pad == null) return;
            combo = pad.buttons[8] == 0f || pad.buttons[9] == 0f;
            for (int i = 0; i < BUTTONS; i++) {
                if (XUSB[i] == 0) continue;
                final boolean down = (bits & XUSB[i]) != 0;
                if (down && pad.buttons[i] == 0f) pressed |= XUSB[i];
                pad.buttons[i] = down ? 1f : 0f;
            }
            pad.buttons[6] = lt / 255f;
            pad.buttons[7] = rt / 255f;
            pad.axes[0] = Math.max(-1f, lx / 32767f);
            pad.axes[1] = -Math.max(-1f, ly / 32767f);
            pad.axes[2] = Math.max(-1f, rx / 32767f);
            pad.axes[3] = -Math.max(-1f, ry / 32767f);
            combo = combo && pad.buttons[8] > 0f && pad.buttons[9] > 0f;
            push(pad, android.os.SystemClock.uptimeMillis());
        }
        final Listener l = listener;
        if (l == null) return;
        if (combo) l.onMenuCombo();
        if (pressed != 0) l.onUsbButtons(pressed);
    }

    @Override
    public void onUsbPadGone(int id) {
        synchronized (lock) {
            final Pad pad = pads.get(usbKey(id));
            if (pad == null) return;
            final PadLink l = link;
            if (l != null) l.remove(pad.index);
            pads.remove(usbKey(id));
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean canVibrate(InputDevice device) {
        if (android.os.Build.VERSION.SDK_INT >= 31 && device.getVibratorManager().getVibratorIds().length >= 2) return true;
        final Vibrator vibrator = device.getVibrator();
        return vibrator != null && vibrator.hasVibrator();
    }

    private static void describe(Pad pad) {
        final InputDevice device = pad.deviceId < 0 ? null : InputDevice.getDevice(pad.deviceId);
        if (device == null) {
            pad.name = pad.deviceId < 0 ? "USB controller" : "Controller";
            pad.rumbles = pad.deviceId < 0;
            return;
        }
        pad.name = device.getName();
        pad.rumbles = canVibrate(device);
    }

    private void dropRemovedLocked() {
        for (int i = pads.size() - 1; i >= 0; i--) {
            // USB pads (negative ids) say themselves when they are gone.
            if (pads.keyAt(i) < 0 || InputDevice.getDevice(pads.keyAt(i)) != null) continue;
            final PadLink l = link;
            if (l != null) l.remove(pads.valueAt(i).index);
            pads.removeAt(i);
        }
    }

    /** JSON array of connected pads, polled by web/gamepad.js. */
    @JavascriptInterface
    public String gamepads() {
        StringBuilder out = new StringBuilder(256);
        synchronized (lock) {
            dropRemovedLocked();
            out.append('[');
            for (int i = 0; i < pads.size(); i++) {
                Pad pad = pads.valueAt(i);
                if (i > 0) out.append(',');
                out.append("{\"index\":").append(pad.index)
                        .append(",\"id\":").append(org.json.JSONObject.quote(pad.name))
                        .append(",\"source\":\"").append(pad.deviceId < 0 ? "usb" : "android")
                        .append("\",\"rumble\":").append(pad.rumbles)
                        .append(",\"buttons\":[");
                final float[] buttons = faces(pad);
                for (int b = 0; b < BUTTONS; b++) {
                    if (b > 0) out.append(',');
                    out.append(String.format(Locale.ROOT, "%.3f", buttons[b]));
                }
                out.append("],\"axes\":[");
                for (int a = 0; a < 4; a++) {
                    if (a > 0) out.append(',');
                    out.append(String.format(Locale.ROOT, "%.4f", pad.axes[a]));
                }
                out.append("]}");
            }
            out.append(']');
        }
        return out.toString();
    }

    /** The page's "Change PC" menu item. */
    @JavascriptInterface
    public void changeHost() {
        final Listener l = listener;
        if (l != null) l.onChangeHost();
    }

    /** Plays host rumble (0..1 per motor) on the controller in the given slot. */
    @JavascriptInterface
    public boolean rumble(int index, double strong, double weak) {
        int deviceId = Integer.MIN_VALUE;
        synchronized (lock) {
            for (int i = 0; i < pads.size(); i++) {
                if (pads.valueAt(i).index == index) deviceId = pads.valueAt(i).deviceId;
            }
        }
        if (deviceId < 0) {
            final UsbPads u = usb;
            return u != null && deviceId != Integer.MIN_VALUE && u.rumble(-1 - deviceId, strong, weak);
        }
        final InputDevice device = InputDevice.getDevice(deviceId);
        if (device == null) return false;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            // Two motors where Android offers them: the strong one first, then the weak one.
            final android.os.VibratorManager manager = device.getVibratorManager();
            final int[] ids = manager.getVibratorIds();
            if (ids.length >= 2) {
                final android.os.CombinedVibration.ParallelCombination both = android.os.CombinedVibration.startParallel();
                boolean any = false;
                for (int i = 0; i < 2; i++) {
                    final VibrationEffect effect = effect(i == 0 ? strong : weak, manager.getVibrator(ids[i]));
                    if (effect == null) continue;
                    both.addVibrator(ids[i], effect);
                    any = true;
                }
                if (any) manager.vibrate(both.combine());
                else manager.cancel();
                return true;
            }
        }
        final Vibrator vibrator = device.getVibrator();
        if (vibrator == null || !vibrator.hasVibrator()) return false;
        final VibrationEffect effect = effect(Math.max(strong, weak), vibrator);
        if (effect == null) vibrator.cancel();
        else vibrator.vibrate(effect);
        return true;
    }

    /** A vibration that lasts until the game changes it, or null for "off". */
    private static VibrationEffect effect(double level, Vibrator vibrator) {
        if (level <= 0.0) return null;
        // Simple motors only know on and off; asking them for a strength can do nothing.
        final int amplitude = vibrator.hasAmplitudeControl()
                ? (int) Math.max(1, Math.min(255, Math.round(level * 255.0))) : VibrationEffect.DEFAULT_AMPLITUDE;
        return VibrationEffect.createOneShot(5000, amplitude);
    }
}
