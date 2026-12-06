package com.didi.phonecontroller;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Phone Controller: the phone itself becomes a Bluetooth gamepad (+ keyboard for extra keys like NITRO).
 * Pair it once from the PC / tablet / TV Bluetooth settings, then it reconnects by itself. No server needed.
 */
@SuppressLint("MissingPermission")   // permissions are requested in ensurePermissions() before any Bluetooth call
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1, REQ_ENABLE = 2, REQ_VISIBLE = 3;
    private static final String PREFS = "controller", K_LAST = "last_host";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final GamepadState state = new GamepadState();

    private BluetoothAdapter adapter;
    private BluetoothHidDevice hid;
    private volatile BluetoothDevice host;     // the PC / TV we are connected to
    private boolean registered = false;
    private String status = "Starting Bluetooth…";

    private WebView webView;
    private boolean playing = false;
    private TextView statusText;
    private LinearLayout deviceList;

    // ------------------------------------------------------------------ lifecycle
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        adapter = bm == null ? null : bm.getAdapter();
        buildWebView();
        showSetup();
        if (adapter == null) {
            setStatus("This phone has no Bluetooth.", false);
            return;
        }
        if (ensurePermissions()) startBluetooth();
    }

    @Override
    protected void onDestroy() {
        if (hid != null) {
            try {
                state.releaseAll();
                if (host != null) {
                    hid.sendReport(host, GamepadState.ID_PAD, state.padReport());
                    hid.sendReport(host, GamepadState.ID_KEYS, state.keyReport());
                }
                hid.unregisterApp();
            } catch (Exception ignored) { }
            adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
        }
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (playing) showSetup(); else super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && playing) hideSystemBars();
    }

    // ------------------------------------------------------------------ permissions + Bluetooth on
    private boolean ensurePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            List<String> need = new ArrayList<>();
            for (String p : new String[] {Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
            }
            if (!need.isEmpty()) {
                requestPermissions(need.toArray(new String[0]), REQ_PERMS);
                return false;
            }
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_PERMS) return;
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                setStatus("Bluetooth permission is needed. Allow \"Nearby devices\" in the app settings.", false);
                return;
            }
        }
        startBluetooth();
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_ENABLE) {
            if (adapter.isEnabled()) startBluetooth(); else setStatus("Turn Bluetooth on to use the controller.", false);
        }
    }

    private void startBluetooth() {
        if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
            return;
        }
        if (hid != null) return;
        boolean ok = adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (profile != BluetoothProfile.HID_DEVICE) return;
                hid = (BluetoothHidDevice) proxy;
                register();
            }

            @Override
            public void onServiceDisconnected(int profile) {
                hid = null;
                registered = false;
                host = null;
                setStatus("Bluetooth stopped. Reopen the app.", false);
            }
        }, BluetoothProfile.HID_DEVICE);
        if (!ok) setStatus("This phone does not allow Bluetooth controller mode.", false);
    }

    private void register() {
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "Phone Controller", "Phone game controller", "Didi",
                (byte) (BluetoothHidDevice.SUBCLASS1_KEYBOARD | BluetoothHidDevice.SUBCLASS2_GAMEPAD),
                GamepadState.DESCRIPTOR);
        boolean ok = hid.registerApp(sdp, null, null, getMainExecutor(), callback);
        if (!ok) setStatus("Could not start controller mode. Close other controller apps and try again.", false);
    }

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean isRegistered) {
            registered = isRegistered;
            if (!isRegistered) {
                host = null;
                setStatus("Controller mode stopped (another app may have taken it).", false);
                return;
            }
            setStatus("Ready. Connect from your PC, or tap a device below.", false);
            refreshDevices();
            // reconnect to the device we used last time
            String last = prefs().getString(K_LAST, null);
            BluetoothDevice target = pluggedDevice;
            if (target == null && last != null && BluetoothAdapter.checkBluetoothAddress(last)) {
                target = adapter.getRemoteDevice(last);
            }
            if (target != null && target.getBondState() == BluetoothDevice.BOND_BONDED) {
                setStatus("Reconnecting to " + name(target) + "…", false);
                hid.connect(target);
            }
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int s) {
            if (s == BluetoothProfile.STATE_CONNECTED) {
                host = device;
                prefs().edit().putString(K_LAST, device.getAddress()).apply();
                setStatus("Connected to " + name(device), true);
                ui.post(() -> { if (!playing) showController(); });
            } else if (s == BluetoothProfile.STATE_DISCONNECTED) {
                if (device.equals(host)) host = null;
                state.releaseAll();
                setStatus("Disconnected from " + name(device) + ". Press Back to reconnect.", false);
            } else if (s == BluetoothProfile.STATE_CONNECTING) {
                setStatus("Connecting to " + name(device) + "…", false);
            }
        }

        @Override
        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            byte[] r = id == GamepadState.ID_KEYS ? state.keyReport() : state.padReport();
            hid.replyReport(device, type, id == 0 ? GamepadState.ID_PAD : id, r);
        }

        @Override
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            hid.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
        }
    };

    // ------------------------------------------------------------------ page -> Bluetooth
    /** Called by the controller page (from a WebView thread) for every button / stick change. */
    private class Bridge {
        @JavascriptInterface
        public void send(String json) {
            BluetoothDevice h = host;
            if (hid == null || h == null) return;
            int changed;
            try { changed = state.apply(new JSONObject(json)); } catch (Exception e) { return; }
            if ((changed & GamepadState.ID_PAD) != 0) hid.sendReport(h, GamepadState.ID_PAD, state.padReport());
            if ((changed & GamepadState.ID_KEYS) != 0) hid.sendReport(h, GamepadState.ID_KEYS, state.keyReport());
        }

        @JavascriptInterface
        public String status() { return status; }

        @JavascriptInterface
        public boolean isConnected() { return host != null; }
    }

    // ------------------------------------------------------------------ screens
    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void buildWebView() {
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#12141A"));
        webView.setLongClickable(false);
        webView.setOnLongClickListener(v -> true);
        webView.setHapticFeedbackEnabled(false);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // saves your layout and settings
        s.setAllowFileAccess(true);            // the page is inside the app
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        webView.addJavascriptInterface(new Bridge(), "AndroidHid");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest req) {
                return true;                   // the controller never navigates away
            }
        });
        webView.loadUrl("file:///android_asset/controller.html");
    }

    private void showController() {
        playing = true;
        ViewGroup parent = (ViewGroup) webView.getParent();
        if (parent != null) parent.removeView(webView);
        setContentView(webView);
        webView.onResume();
        hideSystemBars();
        pushStatus();
    }

    private void showSetup() {
        playing = false;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#12141A"));
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Phone Controller");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#AAB0C0"));
        statusText.setPadding(0, dp(6), 0, dp(10));
        statusText.setText(status);
        root.addView(statusText);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button play = new Button(this);
        play.setText("Open controller ▶");
        play.setOnClickListener(v -> showController());
        row.addView(play);
        Button visible = new Button(this);
        visible.setText("Pair new device");
        visible.setOnClickListener(v -> makeVisible());
        row.addView(visible);
        root.addView(row);

        TextView help = new TextView(this);
        help.setTextColor(Color.parseColor("#8890A0"));
        help.setTextSize(13);
        help.setPadding(0, dp(8), 0, dp(4));
        help.setText("First time: tap \"Pair new device\", then on the PC open Settings → Bluetooth → Add device "
                + "and choose \"" + phoneName() + "\". After that it connects by itself.\n"
                + "Already paired devices:");
        root.addView(help);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(deviceList);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        showSystemBars();
        refreshDevices();
    }

    private void refreshDevices() {
        if (deviceList == null || adapter == null || !registered) return;
        deviceList.removeAllViews();
        Set<BluetoothDevice> bonded;
        try { bonded = adapter.getBondedDevices(); } catch (SecurityException e) { return; }
        for (BluetoothDevice d : bonded) {
            Button b = new Button(this);
            boolean isHost = d.equals(host);
            b.setText((isHost ? "✓ " : "Connect to ") + name(d));
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> {
                if (hid == null) return;
                if (host != null && !d.equals(host)) hid.disconnect(host);
                setStatus("Connecting to " + name(d) + "…", false);
                hid.connect(d);
            });
            deviceList.addView(b);
        }
    }

    private void makeVisible() {
        Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
        i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
        try { startActivityForResult(i, REQ_VISIBLE); } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ helpers
    private void setStatus(String text, boolean ok) {
        ui.post(() -> {
            status = text;
            if (statusText != null) statusText.setText(text);
            refreshDevices();
            pushStatus();
        });
    }

    private void pushStatus() {
        if (webView == null) return;
        String js = "window.btStatus && window.btStatus(" + JSONObject.quote(status) + "," + (host != null) + ")";
        webView.evaluateJavascript(js, null);
    }

    private String name(BluetoothDevice d) {
        try { String n = d.getName(); return n != null ? n : d.getAddress(); } catch (SecurityException e) { return "device"; }
    }

    private String phoneName() {
        try { String n = adapter == null ? null : adapter.getName(); return n != null ? n : "this phone"; }
        catch (SecurityException e) { return "this phone"; }
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @SuppressWarnings("deprecation")
    private void showSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
