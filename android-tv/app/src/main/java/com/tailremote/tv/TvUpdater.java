package com.tailremote.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Checks this project's latest GitHub release for a newer TV app and installs it
 * when the user agrees. The release's latest.json names the APK's version code,
 * URL and SHA-256; the download must match that hash, and Android only accepts
 * the update if it is signed with the same key as the installed app.
 */
final class TvUpdater {
    static final String MANIFEST_URL =
            "https://github.com/LotDog1984/Tailremote-Game-Stream/releases/download/latest/latest.json";
    static final String ACTION_INSTALL_STATUS = "com.tailremote.gamestream.tv.INSTALL_STATUS";
    private static final String URL_PREFIX = "https://github.com/LotDog1984/Tailremote-Game-Stream/releases/download/";
    private static final int MAX_APK_BYTES = 64 * 1024 * 1024;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean busy;
    /** Busy with the check itself, before anything is offered or downloaded. */
    private volatile boolean checking;
    /** Shows how a check that the person asked for went. */
    private Progress progress;
    private long askedMs;

    interface Progress {
        /** Called on the main thread with the text to show. */
        void show(int text);
    }

    TvUpdater(Activity activity) {
        this.activity = activity;
    }

    /** Looks for an update in the background; asks the user only if one exists. */
    void checkAsync() {
        // After "Later", leave the person alone for a while.
        if (busy || (askedMs != 0 && SystemClock.elapsedRealtime() - askedMs < 6 * 3600_000L)) return;
        check();
    }

    /** The person asked: checks right away, also after "Later", and always says how it went. */
    void checkNow(Progress progress) {
        if (busy && !checking) {
            // Already offering or downloading one.
            Toast.makeText(activity, R.string.update_downloading, Toast.LENGTH_SHORT).show();
            return;
        }
        this.progress = progress;
        progress.show(R.string.update_checking);
        if (!busy) check();
    }

    private void done(int text) {
        main.post(() -> {
            final Progress p = progress;
            progress = null;
            if (p != null) p.show(text);
        });
    }

    private void check() {
        busy = true;
        checking = true;
        new Thread(() -> {
            try {
                final JSONObject manifest = new JSONObject(new String(get(MANIFEST_URL, 256 * 1024), "UTF-8"));
                final JSONObject tv = manifest.getJSONObject("platforms").getJSONObject("android-tv");
                final int remoteCode = tv.getInt("versionCode");
                final String version = tv.optString("version", String.valueOf(remoteCode));
                final String url = tv.getString("url");
                final String sha = tv.getString("sha256").toLowerCase(Locale.ROOT);
                if (remoteCode <= installedVersionCode() || !url.startsWith(URL_PREFIX) || !sha.matches("[0-9a-f]{64}")) {
                    busy = false;
                    done(R.string.update_none);
                    return;
                }
                done(R.string.update_title);
                main.post(() -> ask(version, url, sha));
            } catch (Exception e) {
                busy = false; // offline or no release yet: try again next launch
                done(R.string.update_unreachable);
            } finally {
                checking = false;
            }
        }, "tv-update-check").start();
    }

    @SuppressWarnings("deprecation")
    private long installedVersionCode() throws Exception {
        PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }

    String installedVersion() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void ask(String version, String url, String sha) {
        if (activity.isFinishing()) {
            busy = false;
            return;
        }
        askedMs = SystemClock.elapsedRealtime();
        new AlertDialog.Builder(activity)
                .setTitle(R.string.update_title)
                .setMessage(activity.getString(R.string.update_message, version))
                .setPositiveButton(R.string.update_install, (d, w) -> download(url, sha))
                .setNegativeButton(R.string.update_later, (d, w) -> busy = false)
                .setOnCancelListener(d -> busy = false)
                .show()
                .getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
    }

    private void download(String url, String sha) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            // Android asks once per app: allow "Install unknown apps" for TailRemote TV.
            Toast.makeText(activity, R.string.update_allow, Toast.LENGTH_LONG).show();
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
            busy = false;
            return;
        }
        Toast.makeText(activity, R.string.update_downloading, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                final byte[] apk = get(url, MAX_APK_BYTES);
                if (!sha.equals(sha256(apk))) throw new SecurityException("checksum");
                final File file = new File(activity.getCacheDir(), "update.apk");
                try (OutputStream out = new FileOutputStream(file)) {
                    out.write(apk);
                }
                main.post(() -> install(file));
            } catch (Exception e) {
                main.post(() -> {
                    busy = false;
                    Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show();
                });
            }
        }, "tv-update-download").start();
    }

    private void install(File apk) {
        try {
            PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(activity.getPackageName());
            final int id = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(id)) {
                try (OutputStream out = session.openWrite("update.apk", 0, apk.length());
                     InputStream in = new FileInputStream(apk)) {
                    byte[] buf = new byte[65536];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    session.fsync(out);
                }
                Intent status = new Intent(activity, MainActivity.class).setAction(ACTION_INSTALL_STATUS);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pending = PendingIntent.getActivity(activity, 1, status, flags);
                session.commit(pending.getIntentSender());
            }
        } catch (Exception e) {
            busy = false;
            Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show();
        }
    }

    /** Called from MainActivity.onNewIntent with the installer's status. */
    @SuppressWarnings("deprecation")
    void onInstallStatus(Intent intent) {
        final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Android shows its own confirmation; nothing installs without the user's OK.
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) activity.startActivity(confirm);
            return;
        }
        busy = false;
        if (status != PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show();
        }
    }

    private static byte[] get(String url, int maxBytes) throws Exception {
        if (!url.startsWith("https://")) throw new SecurityException("https only");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true); // GitHub release downloads redirect to its HTTPS file host
        try {
            if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
            if (!c.getURL().getProtocol().equals("https")) throw new SecurityException("redirected off HTTPS");
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    if (out.size() > maxBytes) throw new IllegalStateException("too large");
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }
}
