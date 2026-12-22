package com.tailremote.tv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.Surface;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Google TV / Android TV client: a full-screen viewer for a TailRemote host,
 * with controllers read natively (see GamepadBridge).
 */
public final class MainActivity extends Activity {
    private static final String PREFS = "tailremote";
    private static final String KEY_URL = "hostUrl";
    private static final long BACK_TWICE_MS = 2000;

    private final GamepadBridge gamepads = new GamepadBridge();
    private final TvUpdater updater = new TvUpdater(this);
    private WebView web;
    private HostDiscovery discovery;
    /** Plays the video itself on TVs; see NativeRtc. */
    private NativeRtc rtc;
    private UsbPads usbPads;
    private FrameLayout stage;
    private volatile Surface videoSurface;
    private volatile int surfaceGeneration;
    private SurfaceView videoView;
    private int videoWidth;
    private int videoHeight;
    private long lastBackAt;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        gamepads.setContext(this);
        applyDisplayMode(0, false);
        // Phones keep the web player, which supports pinch to zoom; TVs need the faster native one.
        rtc = new NativeRtc(this, new NativeRtc.Screen() {
            @Override
            public Surface videoSurface() {
                return videoSurface;
            }

            @Override
            public int surfaceGeneration() {
                return surfaceGeneration;
            }

            @Override
            public void videoSize(int width, int height) {
                runOnUiThread(() -> {
                    videoWidth = width;
                    videoHeight = height;
                    fitVideo();
                });
            }

            @Override
            @SuppressWarnings("deprecation")
            public float refreshRate() {
                final android.view.Display display = getWindowManager().getDefaultDisplay();
                // The first can be a lower rate Android sets aside for this app.
                return Math.max(display.getRefreshRate(), display.getMode().getRefreshRate());
            }

            @Override
            public void frameRate(int fps, boolean exact) {
                runOnUiThread(() -> applyDisplayMode(fps, exact));
            }

            @Override
            public String appVersion() {
                return updater.installedVersion();
            }

            @Override
            @SuppressWarnings("deprecation")
            public String displayModes() {
                final java.util.TreeMap<String, java.util.TreeSet<Integer>> modes = new java.util.TreeMap<>();
                for (android.view.Display.Mode mode : getWindowManager().getDefaultDisplay().getSupportedModes()) {
                    modes.computeIfAbsent(mode.getPhysicalWidth() + "×" + mode.getPhysicalHeight(),
                            size -> new java.util.TreeSet<>()).add(Math.round(mode.getRefreshRate()));
                }
                return modes.toString().replaceAll("[{}\\[\\]]", "").replace("=", " @ ")
                        + (askedMode == null ? "" : "; asked for " + askedMode);
            }

            @Override
            public String usbStatus() {
                return usbPads == null ? "" : usbPads.status();
            }

            @Override
            public void retryUsb() {
                runOnUiThread(() -> usbPads.retry());
            }
        }, gamepads.isTv());
        gamepads.setLink(rtc.pads());
        usbPads = new UsbPads(this, gamepads);
        gamepads.setUsb(usbPads);
        final android.hardware.input.InputManager inputs =
                (android.hardware.input.InputManager) getSystemService(INPUT_SERVICE);
        if (inputs != null) inputs.registerInputDeviceListener(deviceListener, null);
        gamepads.setListener(new GamepadBridge.Listener() {
            @Override
            public void onMenuCombo() {
                runOnUiThread(() -> {
                    if (web != null) web.evaluateJavascript("window.tailremoteTv && window.tailremoteTv.menu()", null);
                });
            }

            @Override
            public void onChangeHost() {
                runOnUiThread(() -> showSetup(prefs().getString(KEY_URL, "")));
            }

            @Override
            public void onUsbButtons(int pressed) {
                runOnUiThread(() -> navigateWithUsbPad(pressed));
            }
        });
        final String url = prefs().getString(KEY_URL, "");
        if (url.isEmpty()) showSetup(null);
        else showViewer(url);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (TvUpdater.ACTION_INSTALL_STATUS.equals(intent.getAction())) updater.onInstallStatus(intent);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private static final String KEY_RECENT = "recentHosts";
    private static final int MAX_RECENT = 5;

    /** A large button with a clear focus highlight, for use with a remote's D-pad. */
    private Button tvButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(24), dp(14), dp(24), dp(14));
        b.setFocusable(true);
        android.graphics.drawable.GradientDrawable normal = new android.graphics.drawable.GradientDrawable();
        normal.setCornerRadius(dp(14));
        normal.setColor(Color.rgb(31, 41, 55));
        normal.setStroke(dp(2), Color.rgb(55, 65, 81));
        android.graphics.drawable.GradientDrawable focused = new android.graphics.drawable.GradientDrawable();
        focused.setCornerRadius(dp(14));
        focused.setColor(Color.rgb(30, 58, 138));
        focused.setStroke(dp(3), Color.rgb(96, 165, 250));
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[]{}, normal);
        b.setBackground(bg);
        b.setOnFocusChangeListener((v, has) -> v.animate().scaleX(has ? 1.03f : 1f).scaleY(has ? 1.03f : 1f).setDuration(120).start());
        return b;
    }

    private TextView heading(int text) {
        TextView h = new TextView(this);
        h.setText(text);
        h.setTextColor(Color.rgb(148, 163, 184));
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        h.setPadding(0, dp(20), 0, dp(8));
        return h;
    }

    private LinearLayout.LayoutParams rowParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                gamepads.isTv() ? dp(640) : LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(10);
        return p;
    }

    private java.util.List<String> recentHosts() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String line : prefs().getString(KEY_RECENT, "").split("\n")) {
            if (!line.trim().isEmpty() && !out.contains(line.trim())) out.add(line.trim());
        }
        String last = prefs().getString(KEY_URL, "");
        if (!last.isEmpty() && !out.contains(last)) out.add(0, last);
        return out;
    }

    private void connectTo(String url) {
        java.util.List<String> recent = recentHosts();
        recent.remove(url);
        recent.add(0, url);
        while (recent.size() > MAX_RECENT) recent.remove(recent.size() - 1);
        prefs().edit().putString(KEY_URL, url).putString(KEY_RECENT, String.join("\n", recent)).apply();
        showViewer(url);
    }

    private void showSetup(String current) {
        destroyWeb();
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(17, 24, 39));
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int padX = gamepads.isTv() ? dp(64) : dp(20);
        int padY = gamepads.isTv() ? dp(40) : dp(20);
        root.setPadding(padX, padY, padX, padY);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText(R.string.setup_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        root.addView(title);

        // PCs found on this network: pick one with the D-pad and OK, no typing needed.
        root.addView(heading(R.string.setup_found));
        final LinearLayout found = new LinearLayout(this);
        found.setOrientation(LinearLayout.VERTICAL);
        root.addView(found);
        final TextView searching = new TextView(this);
        searching.setText(R.string.setup_searching);
        searching.setTextColor(Color.rgb(203, 213, 225));
        searching.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        found.addView(searching);
        final java.util.Set<String> seen = new java.util.HashSet<>();
        userMovedOnSetup = false;
        final HostDiscovery.Listener onFound = (name, url) -> {
            if (!seen.add(url)) return;
            if (searching.getParent() != null) found.removeView(searching);
            Button b = tvButton(name + "\n" + url);
            b.setOnClickListener(v -> connectTo(url));
            // Home network addresses go first and get the focus: they work without Tailscale.
            final boolean lan = url.startsWith("http://");
            if (lan) found.addView(b, 0, rowParams());
            else found.addView(b, rowParams());
            if (!userMovedOnSetup && (lan || getCurrentFocus() == null || getCurrentFocus() instanceof EditText)) b.requestFocus();
        };
        discovery = new HostDiscovery(this, onFound);
        discovery.start();

        Button rescan = tvButton(getString(R.string.setup_rescan));
        rescan.setGravity(Gravity.CENTER);
        rescan.setOnClickListener(v -> {
            if (discovery != null) discovery.stop();
            seen.clear();
            found.removeAllViews();
            found.addView(searching);
            discovery = new HostDiscovery(this, onFound);
            discovery.start();
        });
        root.addView(rescan, rowParams());

        java.util.List<String> recent = recentHosts();
        Button firstRecent = null;
        if (!recent.isEmpty()) {
            root.addView(heading(R.string.setup_recent));
            for (String url : recent) {
                Button b = tvButton(url);
                b.setOnClickListener(v -> connectTo(url));
                root.addView(b, rowParams());
                if (firstRecent == null) firstRecent = b;
            }
        }

        root.addView(heading(R.string.setup_manual));
        TextView hint = new TextView(this);
        hint.setText(R.string.setup_hint);
        hint.setTextColor(Color.rgb(203, 213, 225));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hint.setPadding(0, 0, 0, dp(10));
        root.addView(hint, rowParams());

        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_GO);
        input.setTextColor(Color.WHITE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        input.setHintTextColor(Color.GRAY);
        input.setHint("192.168.1.20");
        if (current != null) input.setText(current);
        root.addView(input, rowParams());

        Button connect = tvButton(getString(R.string.setup_connect));
        connect.setGravity(Gravity.CENTER);
        root.addView(connect, rowParams());

        final Runnable submit = () -> {
            String value = normalizeTyped(input.getText().toString());
            if (!value.startsWith("http://") && !value.startsWith("https://")) {
                Toast.makeText(this, R.string.setup_invalid, Toast.LENGTH_LONG).show();
                return;
            }
            connectTo(value);
        };
        connect.setOnClickListener(v -> submit.run());
        input.setOnEditorActionListener((v, actionId, event) -> {
            submit.run();
            return true;
        });
        setContentView(scroll);
        if (firstRecent != null) firstRecent.requestFocus();
        else input.requestFocus();
    }

    /** Moves around the app's own screens (not the page, which reads the controller itself). */
    private void navigateWithUsbPad(int pressed) {
        if (web != null) return;
        userMovedOnSetup = true;
        final View focus = getCurrentFocus();
        if ((pressed & 0x2000) != 0) {
            onBackPressed();
            return;
        }
        if (focus == null) return;
        if ((pressed & 0x1000) != 0) {
            focus.performClick();
            return;
        }
        final int direction = (pressed & 0x0001) != 0 ? View.FOCUS_UP : (pressed & 0x0002) != 0 ? View.FOCUS_DOWN
                : (pressed & 0x0004) != 0 ? View.FOCUS_LEFT : (pressed & 0x0008) != 0 ? View.FOCUS_RIGHT : 0;
        final View next = direction == 0 ? null : focus.focusSearch(direction);
        if (next != null) next.requestFocus(direction);
    }

    private android.view.Display.Mode homeMode;
    private volatile String askedMode;
    private int modeRequest;

    private static boolean sameSize(android.view.Display.Mode a, android.view.Display.Mode b) {
        return a.getPhysicalWidth() == b.getPhysicalWidth() && a.getPhysicalHeight() == b.getPhysicalHeight();
    }

    private static boolean multipleOf(android.view.Display.Mode mode, int fps) {
        final float ratio = mode.getRefreshRate() / fps;
        return ratio > 0.9f && Math.abs(ratio - Math.round(ratio)) < 0.02f;
    }

    /**
     * TVs and phones often run the interface at 60 Hz even when the panel can do
     * 120 or more. Uses the fastest mode at the screen's own resolution, or one that
     * fits the frame rate evenly. When the person picked a rate that only a lower
     * resolution reaches (many TVs do 120 Hz only at 1080p), that mode is used.
     */
    @SuppressWarnings("deprecation")
    private void applyDisplayMode(int fps, boolean exact) {
        final android.view.Display display = getWindowManager().getDefaultDisplay();
        if (homeMode == null) homeMode = display.getMode();
        android.view.Display.Mode fastest = homeMode;
        android.view.Display.Mode even = null;
        android.view.Display.Mode smaller = null;
        for (android.view.Display.Mode mode : display.getSupportedModes()) {
            if (sameSize(mode, homeMode)) {
                if (mode.getRefreshRate() > fastest.getRefreshRate()) fastest = mode;
                if (fps > 0 && multipleOf(mode, fps)
                        && (even == null || mode.getRefreshRate() > even.getRefreshRate())) even = mode;
            } else if (fps > 0 && mode.getRefreshRate() + 1 >= fps) {
                final long area = (long) mode.getPhysicalWidth() * mode.getPhysicalHeight();
                final long best = smaller == null ? 0 : (long) smaller.getPhysicalWidth() * smaller.getPhysicalHeight();
                if (area > best || (area == best && mode.getRefreshRate() < smaller.getRefreshRate())) smaller = mode;
            }
        }
        gamepads.setDisplayHz(fastest.getRefreshRate());
        android.view.Display.Mode chosen = even != null ? even : fastest;
        if (exact && fps > fastest.getRefreshRate() + 1 && smaller != null) chosen = smaller;
        askedMode = chosen.getPhysicalWidth() + "×" + chosen.getPhysicalHeight() + " @ " + Math.round(chosen.getRefreshRate());
        final WindowManager.LayoutParams params = getWindow().getAttributes();
        if (params.preferredDisplayModeId != chosen.getModeId() || params.preferredRefreshRate != 0) {
            params.preferredDisplayModeId = chosen.getModeId();
            params.preferredRefreshRate = 0;
            getWindow().setAttributes(params);
        }
        final int request = ++modeRequest;
        if (fps <= 60) return;
        // Some TVs pass over the exact mode but follow a plain wish for a refresh rate.
        getWindow().getDecorView().postDelayed(() -> {
            if (request != modeRequest || display.getMode().getRefreshRate() + 1 >= fps) return;
            askedMode += ", then any @ " + fps;
            final WindowManager.LayoutParams wish = getWindow().getAttributes();
            wish.preferredDisplayModeId = 0;
            wish.preferredRefreshRate = fps;
            getWindow().setAttributes(wish);
        }, 4000);
    }

    private final android.hardware.input.InputManager.InputDeviceListener deviceListener =
            new android.hardware.input.InputManager.InputDeviceListener() {
                @Override
                public void onInputDeviceAdded(int id) {
                }

                @Override
                public void onInputDeviceRemoved(int id) {
                    gamepads.dropRemoved();
                }

                @Override
                public void onInputDeviceChanged(int id) {
                }
            };

    private android.net.wifi.WifiManager.WifiLock wifiLock;

    /** Keeps Wi-Fi from dozing between packets while the app is on screen. */
    @SuppressWarnings("deprecation")
    private void holdWifi(boolean hold) {
        if (wifiLock == null) {
            final android.net.wifi.WifiManager wifi =
                    (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi == null) return;
            wifiLock = wifi.createWifiLock(Build.VERSION.SDK_INT >= 29
                    ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tailremote:stream");
            wifiLock.setReferenceCounted(false);
        }
        if (hold) wifiLock.acquire();
        else wifiLock.release();
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void showViewer(String url) {
        destroyWeb();
        web = new WebView(this);
        final boolean nativeVideo = rtc.available();
        web.setBackgroundColor(nativeVideo ? Color.TRANSPARENT : Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        web.addJavascriptInterface(gamepads, "TailRemoteAndroid");
        if (nativeVideo) {
            web.addJavascriptInterface(rtc, "TailRemoteRtc");
            rtc.attach(web);
        }
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public android.graphics.Bitmap getDefaultVideoPoster() {
                // No play icon over a video that has not started, or that the app plays itself.
                return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Only the host's own page is loaded; it may ask for audio playback resources.
                request.grant(request.getResources());
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false; // keep the host's pages (login, token links) inside the app
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // Tailscale HTTPS certificates are publicly trusted; never accept a bad one.
                handler.cancel();
                if (view == web) showLoadError(url, getString(R.string.error_certificate));
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view != web || !request.isForMainFrame()) return;
                showLoadError(url, getString(R.string.error_unreachable, String.valueOf(error.getDescription())));
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                if (view == web && request.isForMainFrame()) mainFrameStatus = response.getStatusCode();
            }

            @Override
            public void onPageStarted(WebView view, String pageUrl, android.graphics.Bitmap favicon) {
                if (view == web) {
                    pageLoaded = false;
                    rtc.closeAll();
                }
            }

            @Override
            public void onPageFinished(WebView view, String pageUrl) {
                if (view != web) return;
                pageLoaded = true;
                // The PC answers refusals as plain JSON; show them as a message, not a blank screen.
                view.evaluateJavascript(
                        "(function(){var t=document.contentType||'';"
                                + "if(!/json|text\\/plain/.test(t)&&document.body&&document.body.children.length)return '';"
                                + "return (document.body?document.body.innerText:'').slice(0,400)||'(empty page)';})()",
                        result -> {
                            if (view != web || result == null) return;
                            String text = jsString(result);
                            if (text.isEmpty()) return;
                            showLoadError(url, explainHostError(text, mainFrameStatus));
                        });
            }
        });
        mainFrameStatus = 0;
        pageLoaded = false;
        if (nativeVideo) {
            // The video surface sits behind the page; the page is transparent over the picture.
            stage = new FrameLayout(this);
            stage.setBackgroundColor(Color.BLACK);
            videoView = new SurfaceView(this);
            videoView.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(android.view.SurfaceHolder holder) {
                    surfaceGeneration++;
                    videoSurface = holder.getSurface();
                }

                @Override
                public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {
                }

                @Override
                public void surfaceDestroyed(android.view.SurfaceHolder holder) {
                    if (videoSurface == holder.getSurface()) videoSurface = null;
                }
            });
            videoWidth = 0;
            videoHeight = 0;
            stage.addView(videoView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
            stage.addView(web, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l != or - ol || b - t != ob - ot) v.post(this::fitVideo);
            });
            setContentView(stage);
        } else {
            setContentView(web);
        }
        enterImmersive();
        web.requestFocus();
        // Sticks and triggers arrive as they move, not grouped once per screen refresh.
        if (Build.VERSION.SDK_INT >= 30) {
            web.requestUnbufferedDispatch(android.view.InputDevice.SOURCE_CLASS_JOYSTICK);
        }
        web.loadUrl(url);
        // Asks for the controller now, before the game needs it.
        usbPads.start();
        final WebView started = web;
        started.postDelayed(() -> {
            if (started == web && !pageLoaded) showLoadError(url, getString(R.string.error_timeout));
        }, LOAD_TIMEOUT_MS);
    }

    /** Sizes the video surface to the stream's shape, centred, like the page's "fit" view. */
    private void fitVideo() {
        if (videoView == null || stage == null || videoWidth <= 0 || videoHeight <= 0) return;
        final int width = stage.getWidth();
        final int height = stage.getHeight();
        if (width <= 0 || height <= 0) return;
        final float scale = Math.min((float) width / videoWidth, (float) height / videoHeight);
        final int w = Math.round(videoWidth * scale);
        final int h = Math.round(videoHeight * scale);
        final android.view.ViewGroup.LayoutParams params = videoView.getLayoutParams();
        if (params.width == w && params.height == h) return;
        params.width = w;
        params.height = h;
        videoView.setLayoutParams(params);
    }

    private static final long LOAD_TIMEOUT_MS = 25000;
    private boolean userMovedOnSetup;

    /** Accepts a bare PC address: 192.168.1.20 or 192.168.1.20:7454 becomes the LAN link. */
    static String normalizeTyped(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || value.contains("://")) return value;
        if (value.matches("[A-Za-z0-9.\\-]+(:\\d{1,5})?(/.*)?")) {
            if (value.endsWith(".ts.net") || value.contains(".ts.net:") || value.contains(".ts.net/")) {
                return "https://" + (value.matches(".*:\\d+.*") ? value : value + ":7453");
            }
            String hostPort = value.matches("[^/]*:\\d+.*") ? value : value.replaceFirst("^([^/]+)", "$1:7454");
            return "http://" + hostPort;
        }
        return value;
    }
    private int mainFrameStatus;
    private boolean pageLoaded;

    /** Decodes the JSON string that evaluateJavascript hands back. */
    static String jsString(String json) {
        if (json == null || json.equals("null") || json.length() < 2 || json.charAt(0) != '"') return "";
        try {
            return new org.json.JSONArray("[" + json + "]").getString(0);
        } catch (org.json.JSONException e) {
            return "";
        }
    }

    /** Turns the PC's refusal into a sentence that says what to do. */
    private String explainHostError(String body, int status) {
        String message = body;
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            if (o.has("error")) message = o.optString("error", body);
        } catch (org.json.JSONException ignored) {
            // not JSON: show the text as it is
        }
        if (message.contains("Private same-origin")) return getString(R.string.error_not_allowed);
        if (message.contains("Direct Network is disabled")) return getString(R.string.error_lan_off);
        String prefix = status >= 400 ? "HTTP " + status + ": " : "";
        return getString(R.string.error_host, prefix + message);
    }

    /** A clear message with Try again and Change PC, instead of a blank page. */
    private void showLoadError(String url, String message) {
        if (isFinishing()) return;
        destroyWeb();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(17, 24, 39));
        int pad = gamepads.isTv() ? dp(64) : dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.error_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setGravity(Gravity.CENTER);
        root.addView(title, rowParams());

        TextView body = new TextView(this);
        body.setText(message);
        body.setTextColor(Color.rgb(203, 213, 225));
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, dp(8), 0, dp(4));
        root.addView(body, rowParams());

        TextView where = new TextView(this);
        where.setText(url);
        where.setTextColor(Color.rgb(148, 163, 184));
        where.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        where.setGravity(Gravity.CENTER);
        where.setPadding(0, 0, 0, dp(16));
        root.addView(where, rowParams());

        Button retry = tvButton(getString(R.string.error_retry));
        retry.setGravity(Gravity.CENTER);
        retry.setOnClickListener(v -> showViewer(url));
        root.addView(retry, rowParams());
        Button change = tvButton(getString(R.string.error_change));
        change.setGravity(Gravity.CENTER);
        change.setOnClickListener(v -> showSetup(url));
        root.addView(change, rowParams());

        setContentView(root);
        retry.requestFocus();
    }

    private void destroyWeb() {
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (rtc != null) {
            rtc.attach(null);
            rtc.closeAll();
        }
        if (web == null) return;
        web.stopLoading();
        if (stage != null) stage.removeView(web);
        web.destroy();
        web = null;
        stage = null;
        videoView = null;
        videoSurface = null;
    }

    @SuppressWarnings("deprecation")
    private void enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
            return;
        }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (web == null && event.getAction() == KeyEvent.ACTION_DOWN) userMovedOnSetup = true;
        if (web != null && gamepads.onKeyEvent(event)) return true;
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && web != null) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                // The page handles Back first: it opens its menu during a stream and
                // closes menus and settings. Only on the app list does Back leave.
                final WebView page = web;
                page.evaluateJavascript(
                        "(function(){try{return window.tailremoteTv&&window.tailremoteTv.back()?1:0}catch(e){return 0}})()",
                        result -> {
                            if (page != web || "1".equals(result)) return;
                            final long now = SystemClock.uptimeMillis();
                            if (now - lastBackAt < BACK_TWICE_MS) {
                                showSetup(prefs().getString(KEY_URL, ""));
                            } else {
                                lastBackAt = now;
                                Toast.makeText(this, R.string.exit_hint, Toast.LENGTH_SHORT).show();
                            }
                        });
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (web != null && gamepads.onMotionEvent(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && web != null) enterImmersive();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onStart() {
        super.onStart();
        holdWifi(true);
        if (web != null) usbPads.start();
        // Here rather than at launch: on TVs the app stays open in the background for days.
        updater.checkAsync();
        if (rtc != null) rtc.setBackground(false);
    }

    @Override
    protected void onStop() {
        super.onStop();
        holdWifi(false);
        // Hand the controller back to Android for whatever comes to the front.
        if (usbPads != null) usbPads.stop();
        if (rtc != null) rtc.setBackground(true);
    }

    @Override
    protected void onDestroy() {
        if (usbPads != null) usbPads.stop();
        final android.hardware.input.InputManager inputs =
                (android.hardware.input.InputManager) getSystemService(INPUT_SERVICE);
        if (inputs != null) inputs.unregisterInputDeviceListener(deviceListener);
        destroyWeb();
        super.onDestroy();
    }
}
