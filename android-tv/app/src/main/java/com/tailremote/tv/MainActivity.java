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
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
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
    private long lastBackAt;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        gamepads.setContext(this);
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
        });
        final String url = prefs().getString(KEY_URL, "");
        if (url.isEmpty()) showSetup(null);
        else showViewer(url);
        updater.checkAsync();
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
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(640), LinearLayout.LayoutParams.WRAP_CONTENT);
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
        discovery = new HostDiscovery(this, (name, url) -> {
            if (!seen.add(url)) return;
            if (searching.getParent() != null) found.removeView(searching);
            Button b = tvButton(name + "\n" + url);
            b.setOnClickListener(v -> connectTo(url));
            found.addView(b, rowParams());
            if (getCurrentFocus() == null || getCurrentFocus() instanceof EditText) b.requestFocus();
        });
        discovery.start();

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
        input.setHint("https://my-pc.tail1234.ts.net:7453");
        if (current != null) input.setText(current);
        root.addView(input, rowParams());

        Button connect = tvButton(getString(R.string.setup_connect));
        connect.setGravity(Gravity.CENTER);
        root.addView(connect, rowParams());

        final Runnable submit = () -> {
            String value = input.getText().toString().trim();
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

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void showViewer(String url) {
        destroyWeb();
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        web.addJavascriptInterface(gamepads, "TailRemoteAndroid");
        web.setWebChromeClient(new WebChromeClient() {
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
                Toast.makeText(MainActivity.this, "Certificate error: check the PC address", Toast.LENGTH_LONG).show();
            }
        });
        setContentView(web);
        enterImmersive();
        web.requestFocus();
        web.loadUrl(url);
    }

    private void destroyWeb() {
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (web == null) return;
        web.stopLoading();
        web.destroy();
        web = null;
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
    protected void onDestroy() {
        destroyWeb();
        super.onDestroy();
    }
}
