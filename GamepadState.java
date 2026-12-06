package com.didi.phonecontroller;

import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Holds what is pressed right now and turns it into the two Bluetooth "reports" the PC reads:
 *   report 1 = gamepad (buttons, D-pad, two sticks, two analog triggers)
 *   report 2 = keyboard (so extra buttons like NITRO can press Left Shift)
 */
final class GamepadState {

    /** Tells the PC what our reports look like (a standard HID report descriptor). */
    static final byte[] DESCRIPTOR = bytes(
            // ---- gamepad, report id 1
            0x05, 0x01, 0x09, 0x05, 0xA1, 0x01,
            0x85, 0x01,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x10, 0x81, 0x02,                         // 16 buttons
            0x05, 0x01, 0x09, 0x39, 0x15, 0x00, 0x25, 0x07,
            0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14,
            0x75, 0x04, 0x95, 0x01, 0x81, 0x42,                         // hat switch (D-pad)
            0x65, 0x00, 0x45, 0x00,
            0x75, 0x04, 0x95, 0x01, 0x81, 0x03,                         // padding
            0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x04, 0x81, 0x02, // X Y (left stick) Z Rz (right stick)
            0x05, 0x02, 0x09, 0xC5, 0x09, 0xC4,
            0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02, // brake = LT, gas = RT
            0xC0,
            // ---- keyboard, report id 2
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
            0x85, 0x02,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x08, 0x81, 0x02,                         // Ctrl/Shift/Alt bits
            0x75, 0x08, 0x95, 0x01, 0x81, 0x03,                         // reserved byte
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x15, 0x00, 0x25, 0x65,
            0x75, 0x08, 0x95, 0x06, 0x81, 0x00,                         // up to 6 keys at once
            0xC0);

    static final int ID_PAD = 1, ID_KEYS = 2;

    // Button numbers follow the common Bluetooth-gamepad layout (A=1, B=2, X=4, Y=5, LB=7, RB=8 …),
    // which Android, Steam and most emulators understand out of the box.
    private static int buttonBit(String n) {
        switch (n) {
            case "a": return 0;
            case "b": return 1;
            case "x": return 3;
            case "y": return 4;
            case "lb": return 6;
            case "rb": return 7;
            case "select": return 10;
            case "start": return 11;
            case "home": return 12;
            case "l3": return 13;
            case "r3": return 14;
            default: return -1;
        }
    }

    private int buttons;
    private boolean up, down, left, right;
    private float lx, ly, rx, ry, lt, rt;
    private final Set<String> keysDown = new LinkedHashSet<>();

    /**
     * Applies one message from the controller page. Returns which report changed:
     * ID_PAD, ID_KEYS, 3 for both, or 0 for nothing.
     */
    synchronized int apply(JSONObject m) {
        String t = m.optString("t");
        String n = m.optString("n");
        switch (t) {
            case "btn": {
                boolean d = m.optInt("d") == 1;
                switch (n) {
                    case "up": up = d; return ID_PAD;
                    case "down": down = d; return ID_PAD;
                    case "left": left = d; return ID_PAD;
                    case "right": right = d; return ID_PAD;
                }
                int bit = buttonBit(n);
                if (bit < 0) return 0;
                buttons = d ? buttons | (1 << bit) : buttons & ~(1 << bit);
                return ID_PAD;
            }
            case "axis": {
                float x = clamp((float) m.optDouble("x", 0)), y = clamp((float) m.optDouble("y", 0));
                if ("l".equals(n)) { lx = x; ly = y; } else if ("r".equals(n)) { rx = x; ry = y; } else return 0;
                return ID_PAD;
            }
            case "trig": {
                float v = Math.max(0f, Math.min(1f, (float) m.optDouble("v", 0)));
                if ("lt".equals(n)) lt = v; else if ("rt".equals(n)) rt = v; else return 0;
                return ID_PAD;
            }
            case "key": {
                String k = m.optString("k");
                if (keyCode(k) == 0 && modifierBit(k) == 0) return 0;
                if (m.optInt("d") == 1) keysDown.add(k); else keysDown.remove(k);
                return ID_KEYS;
            }
            case "reset":
                releaseAll();
                return 3;
        }
        return 0;
    }

    synchronized void releaseAll() {
        buttons = 0;
        up = down = left = right = false;
        lx = ly = rx = ry = lt = rt = 0;
        keysDown.clear();
    }

    synchronized byte[] padReport() {
        int b = buttons;
        if (lt > 0.5f) b |= 1 << 8;          // digital LT / RT too, for games that only read buttons
        if (rt > 0.5f) b |= 1 << 9;
        return new byte[] {
                (byte) b, (byte) (b >> 8),
                (byte) hat(),
                axis(lx), axis(ly), axis(rx), axis(ry),
                (byte) Math.round(lt * 255), (byte) Math.round(rt * 255)
        };
    }

    synchronized byte[] keyReport() {
        byte[] r = new byte[8];
        int i = 2;
        for (String k : keysDown) {
            r[0] |= (byte) modifierBit(k);
            int c = keyCode(k);
            if (c != 0 && i < 8) r[i++] = (byte) c;
        }
        return r;
    }

    private int hat() {                       // 0 = up, then clockwise; 8 = nothing pressed
        boolean u = up && !down, d = down && !up, l = left && !right, r = right && !left;
        if (u) return r ? 1 : l ? 7 : 0;
        if (d) return r ? 3 : l ? 5 : 4;
        if (r) return 2;
        if (l) return 6;
        return 8;
    }

    private static byte axis(float v) { return (byte) Math.round(v * 127); }

    private static float clamp(float v) { return Math.max(-1f, Math.min(1f, v)); }

    private static int modifierBit(String k) {
        switch (k) {
            case "ctrl": return 0x01;
            case "shift": return 0x02;
            case "alt": return 0x04;
            case "rshift": return 0x20;
            default: return 0;
        }
    }

    /** USB/Bluetooth keyboard codes for the keys the page offers. */
    private static int keyCode(String k) {
        if (k.length() == 1) {
            char c = k.charAt(0);
            if (c >= 'a' && c <= 'z') return 0x04 + (c - 'a');
            if (c >= '1' && c <= '9') return 0x1E + (c - '1');
            if (c == '0') return 0x27;
        }
        switch (k) {
            case "enter": return 0x28;
            case "esc": return 0x29;
            case "backspace": return 0x2A;
            case "tab": return 0x2B;
            case "space": return 0x2C;
            case "right": return 0x4F;
            case "left": return 0x50;
            case "down": return 0x51;
            case "up": return 0x52;
            default: return 0;
        }
    }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }
}
