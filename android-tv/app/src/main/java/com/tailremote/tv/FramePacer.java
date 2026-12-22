package com.tailremote.tv;

import android.media.MediaCodec;
import android.os.Handler;

import java.util.HashMap;

/**
 * Puts decoded frames on screen without letting a queue form behind it.
 *
 * Android shows every frame it is given in turn. Given more than the screen shows, or
 * after a pause (a TV switching modes stops for a second), the rest would wait in line
 * from then on. So: never more frames than the screen refreshes, always the newest one,
 * and if frames still take several refreshes to appear, leave a few out.
 *
 * Runs on the decoder's thread, except close().
 */
final class FramePacer {
    private static final long WINDOW_NS = 300_000_000L;
    private static final int MAX_TRIES = 8;

    private final MediaCodec codec;
    private final Handler handler;
    private final SurfaceDecoder.Output output;
    private final Runnable showHeld = this::showHeld;
    private final HashMap<Long, Long> handedOver = new HashMap<>();
    private volatile boolean closed;

    private double hz;
    private long hzReadNs;
    /** How many frames the screen can take right now; grows with each refresh. */
    private double room = 2;
    private long roomNs;
    private int held = -1;
    private long heldPtsUs;

    private int skip;
    private int tries;
    private long windowNs;
    private long leastNs = Long.MAX_VALUE;

    FramePacer(MediaCodec codec, Handler handler, SurfaceDecoder.Output output) {
        this.codec = codec;
        this.handler = handler;
        this.output = output;
    }

    void close() {
        closed = true;
        handler.removeCallbacks(showHeld);
    }

    void show(int index, long ptsUs, long now) {
        if (held >= 0) {
            codec.releaseOutputBuffer(held, false);
            held = -1;
        }
        if (skip > 0) {
            skip--;
            codec.releaseOutputBuffer(index, false);
            return;
        }
        refill(now);
        if (hz > 0 && room < 1) {
            held = index;
            heldPtsUs = ptsUs;
            handler.removeCallbacks(showHeld);
            handler.postDelayed(showHeld, (long) Math.ceil((1 - room) * 1000 / hz));
            return;
        }
        hand(index, ptsUs, now);
    }

    private void refill(long now) {
        if (hzReadNs == 0 || now - hzReadNs > 500_000_000L) {
            hz = output.screenHz();
            hzReadNs = now;
        }
        // A touch faster than the screen, so clocks that differ slightly cost no frames.
        room = Math.min(2, room + (now - roomNs) * hz * 1.005 / 1e9);
        roomNs = now;
    }

    private void showHeld() {
        if (closed || held < 0) return;
        final int index = held;
        held = -1;
        final long now = System.nanoTime();
        refill(now);
        try {
            hand(index, heldPtsUs, now);
        } catch (IllegalStateException e) {
            // The decoder just stopped.
        }
    }

    private void hand(int index, long ptsUs, long now) {
        room = Math.max(0, room - 1);
        if (handedOver.size() > 64) handedOver.clear();
        handedOver.put(ptsUs, now);
        // "Due now": of several frames waiting for the same refresh, Android then shows the last.
        codec.releaseOutputBuffer(index, now);
    }

    /** Android reports that a frame is on screen. */
    void shown(long ptsUs, long shownNs) {
        final Long since = handedOver.remove(ptsUs);
        if (since == null || hz <= 0) return;
        leastNs = Math.min(leastNs, shownNs - since);
        if (windowNs == 0) windowNs = shownNs;
        if (shownNs - windowNs < WINDOW_NS) return;
        final boolean queued = leastNs > Math.max(35_000_000L, (long) (3.5e9 / hz));
        windowNs = shownNs;
        leastNs = Long.MAX_VALUE;
        if (!queued) {
            tries = 0;
        } else if (tries < MAX_TRIES) {
            // After a few tries without effect the delay is the TV's own and skipping won't help.
            tries++;
            skip = 2;
        }
    }
}
