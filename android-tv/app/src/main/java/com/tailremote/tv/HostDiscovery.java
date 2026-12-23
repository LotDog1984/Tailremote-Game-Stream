package com.tailremote.tv;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;

/**
 * Finds TailRemote PCs on the local network. The Windows host advertises
 * _tailremote-gs._tcp with TXT name, and either url (Tailscale HTTPS address) or
 * scheme/host/port (Direct Network, LAN mode).
 */
final class HostDiscovery {
    static final String SERVICE_TYPE = "_tailremote-gs._tcp.";

    interface Listener {
        /** Called on the main thread for every PC found (may repeat for the same PC). */
        void onPcFound(KnownPcs.Pc pc);
    }

    private final NsdManager nsd;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<NsdServiceInfo> pending = new ArrayDeque<>();
    private final Listener listener;
    private boolean resolving;
    private boolean running;

    private final NsdManager.DiscoveryListener discovery = new NsdManager.DiscoveryListener() {
        @Override public void onStartDiscoveryFailed(String type, int code) { running = false; }
        @Override public void onStopDiscoveryFailed(String type, int code) {}
        @Override public void onDiscoveryStarted(String type) {}
        @Override public void onDiscoveryStopped(String type) {}
        @Override public void onServiceLost(NsdServiceInfo info) {}

        @Override
        public void onServiceFound(NsdServiceInfo info) {
            main.post(() -> {
                pending.add(info);
                resolveNext();
            });
        }
    };

    HostDiscovery(Context context, Listener listener) {
        this.nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        this.listener = listener;
    }

    void start() {
        if (running || nsd == null) return;
        running = true;
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (RuntimeException e) {
            running = false;
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        pending.clear();
        try {
            nsd.stopServiceDiscovery(discovery);
        } catch (RuntimeException ignored) {
        }
    }

    // Older Android versions resolve one service at a time.
    @SuppressWarnings("deprecation")
    private void resolveNext() {
        if (resolving || !running || pending.isEmpty()) return;
        resolving = true;
        nsd.resolveService(pending.poll(), new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo info, int code) {
                main.post(() -> {
                    resolving = false;
                    resolveNext();
                });
            }

            @Override
            public void onServiceResolved(NsdServiceInfo info) {
                main.post(() -> {
                    resolving = false;
                    if (running) {
                        String url = urlFor(info);
                        if (url != null && !KnownPcs.isAddress(url)) url = null;
                        final boolean tailscale = url != null && KnownPcs.isTailscale(url);
                        String lan = lanUrlFor(info);
                        if (lan == null && !tailscale) lan = url;
                        if (lan != null || tailscale) {
                            listener.onPcFound(new KnownPcs.Pc(nameFor(info), lan, tailscale ? url : null));
                        }
                    }
                    resolveNext();
                });
            }
        });
    }

    private static String txt(NsdServiceInfo info, String key) {
        final Map<String, byte[]> attrs = info.getAttributes();
        final byte[] v = attrs == null ? null : attrs.get(key);
        return v == null ? "" : new String(v, StandardCharsets.UTF_8).trim();
    }

    private static String nameFor(NsdServiceInfo info) {
        final String name = txt(info, "name");
        return name.isEmpty() ? info.getServiceName() : name;
    }

    /** The PC's LAN address, sent next to its Tailscale address when LAN mode is on. */
    static String lanUrlFor(NsdServiceInfo info) {
        final String lan = txt(info, "lan");
        return lan.startsWith("http://") && KnownPcs.isAddress(lan) ? lan : null;
    }

    @SuppressWarnings("deprecation")
    static String urlFor(NsdServiceInfo info) {
        final String url = txt(info, "url");
        if (url.startsWith("https://") || url.startsWith("http://")) return url;
        String host = txt(info, "host");
        if (host.isEmpty()) {
            final InetAddress addr = info.getHost();
            if (addr == null) return null;
            host = addr.getHostAddress();
        }
        if (host.contains(":")) host = "[" + host + "]";
        final String scheme = "https".equals(txt(info, "scheme")) ? "https" : "http";
        int port = info.getPort();
        try {
            final String p = txt(info, "port");
            if (!p.isEmpty()) port = Integer.parseInt(p);
        } catch (NumberFormatException ignored) {
        }
        return scheme + "://" + host + ":" + port + "/";
    }
}
