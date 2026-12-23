package com.tailremote.tv;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * The PCs this app knows. Each has up to two ways in: its home network address and
 * its Tailscale address. The connection screen never shows the addresses; they are
 * remembered here, so Tailscale also works away from home, where a PC can't be found
 * by searching. The Mac and Linux app follows the same rules (desktop-client/pcs.js).
 */
final class KnownPcs {
    static final class Pc {
        final String name;
        /** Null when the PC has no such address. */
        final String lan;
        final String tailscale;

        Pc(String name, String lan, String tailscale) {
            this.name = name;
            this.lan = lan;
            this.tailscale = tailscale;
        }

        static Pc fromAddress(String url) {
            return isTailscale(url) ? new Pc(null, null, url) : new Pc(null, url, null);
        }
    }

    private static final int MAX_PCS = 8;
    private static final int PROBE_TIMEOUT_MS = 4000;

    private final List<Pc> pcs = new ArrayList<>();

    /** Reads what {@link #save} wrote: a PC per line, its name and addresses separated by tabs. */
    static KnownPcs load(String saved) {
        final KnownPcs known = new KnownPcs();
        for (String line : saved.split("\n")) {
            final String[] f = line.split("\t", -1);
            if (f.length == 3) known.pcs.add(new Pc(f[0], f[1].isEmpty() ? null : f[1], f[2].isEmpty() ? null : f[2]));
        }
        return known;
    }

    String save() {
        final StringBuilder out = new StringBuilder();
        for (Pc pc : pcs) {
            out.append(pc.name).append('\t').append(pc.lan == null ? "" : pc.lan).append('\t')
                    .append(pc.tailscale == null ? "" : pc.tailscale).append('\n');
        }
        return out.toString();
    }

    List<Pc> list() {
        return new ArrayList<>(pcs);
    }

    /** Adds a PC, or updates the one it already is. A new PC goes first; a known one keeps its place unless first is set. */
    void add(Pc pc, boolean first) {
        String name = pc.name == null ? null : pc.name.replaceAll("[\t\r\n]", " ");
        String lan = pc.lan;
        String tailscale = pc.tailscale;
        int at = -1;
        final List<Pc> others = new ArrayList<>();
        for (Pc old : pcs) {
            if (!same(old, pc)) {
                others.add(old);
                continue;
            }
            if (at < 0) at = others.size();
            if (name == null || name.isEmpty()) name = old.name;
            lan = pick(lan, old.lan);
            tailscale = pick(tailscale, old.tailscale);
        }
        if (name == null || name.isEmpty()) name = nameFromAddress(tailscale != null ? tailscale : lan);
        final Pc merged = new Pc(name, lan, tailscale);
        pcs.clear();
        for (Pc other : others) {
            // A home network address that moved to this PC no longer leads to the other one.
            pcs.add(sameAddress(other.lan, lan) ? new Pc(other.name, null, other.tailscale) : other);
        }
        pcs.add(first || at < 0 ? 0 : at, merged);
        for (int i = pcs.size() - 1; i >= 0; i--) {
            if (pcs.get(i).lan == null && pcs.get(i).tailscale == null) pcs.remove(i);
        }
        while (pcs.size() > MAX_PCS) pcs.remove(pcs.size() - 1);
    }

    private static boolean same(Pc a, Pc b) {
        if (sameAddress(a.tailscale, b.tailscale)) return true;
        if (a.name != null && a.name.equals(b.name)) return true;
        // A home network address can move to another PC, so it only counts while
        // the Tailscale addresses don't say otherwise.
        return sameAddress(a.lan, b.lan) && (a.tailscale == null || b.tailscale == null);
    }

    /** A link with the passcode (/t/CODE) stays when the same address arrives without it. */
    private static String pick(String next, String old) {
        if (next == null) return old;
        return sameAddress(next, old) && next.equals(origin(next) + "/") ? old : next;
    }

    private static String nameFromAddress(String url) {
        final String host = host(url);
        return host.endsWith(".ts.net") ? host.substring(0, host.indexOf('.')) : host;
    }

    /** True for a PC added by its IP address and not found on the network yet, so its name isn't known. */
    static boolean isUnnamed(Pc pc) {
        return pc.name.matches("[0-9.]+|\\[.*");
    }

    static boolean isTailscale(String url) {
        final String host = host(url);
        return url.startsWith("https://") || host.endsWith(".ts.net")
                || host.matches("100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.\\d+\\.\\d+");
    }

    /** Whether text is an address this app can open. */
    static boolean isAddress(String text) {
        return (text.startsWith("http://") || text.startsWith("https://")) && !host(text).isEmpty();
    }

    private static boolean sameAddress(String a, String b) {
        return a != null && b != null && origin(a).equals(origin(b));
    }

    private static String host(String url) {
        try {
            final String host = URI.create(url).getHost();
            return host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String origin(String url) {
        final int port = URI.create(url).getPort();
        return url.substring(0, url.indexOf("://") + 3) + host(url) + (port < 0 ? "" : ":" + port);
    }

    /**
     * Whether the PC lets this device in at an address, which is what the green light
     * means. A PC that refuses (LAN mode off, or not signed in to the same Tailscale
     * account) answers 403. The passcode is left out: wrong tries are counted.
     * Call it off the main thread.
     */
    static boolean probe(String url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(origin(url) + "/").openConnection();
            connection.setConnectTimeout(PROBE_TIMEOUT_MS);
            connection.setReadTimeout(PROBE_TIMEOUT_MS);
            connection.setUseCaches(false);
            final int status = connection.getResponseCode();
            return status > 0 && status != 403 && status < 500;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
