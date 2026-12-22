package com.tailremote.tv;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import org.webrtc.EncodedImage;
import org.webrtc.JavaI420Buffer;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoDecoder;
import org.webrtc.VideoFrame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decodes the stream with the TV's hardware decoder straight onto the screen's
 * video surface, the way Moonlight does: no copy through the GPU or the web page,
 * so the TV keeps up at high resolutions and frame rates, HDR included.
 *
 * WebRTC still gets one callback per frame for its statistics and timing, with an
 * empty buffer of the right size; the picture itself is already on screen.
 */
final class SurfaceDecoder implements VideoDecoder {
    private static final String TAG = "TailRemoteDecoder";

    /** Where the picture goes. */
    interface Output {
        /** The surface to draw on, or null while there is none. */
        Surface surface();

        /** Changes whenever the surface is created anew (Android reuses the same object). */
        int surfaceGeneration();

        void videoSize(int width, int height);

        void frameShown();

        /** A frame captured at this time (the stream's clock) reached the screen this long after it arrived. */
        void frameDelay(long captureMs, long shownNs, double milliseconds);

        /** The stream's frame rate, or 0 while unknown. */
        int streamFps();

        /** The screen's refresh rate now. */
        float screenHz();

        /** Old frames were skipped to get back in step, this many times in a row within seconds. */
        void caughtUp(int inARow);
    }

    /** An encoded frame waiting for the decoder to take it. */
    private static final class Waiting {
        final byte[] data;
        final long ptsUs;
        final boolean keyFrame;

        Waiting(byte[] data, long ptsUs, boolean keyFrame) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.keyFrame = keyFrame;
        }
    }

    /** No picture for this long although frames are waiting: the decoder is stuck. */
    private static final long STUCK_NS = 1_500_000_000L;
    /** How long frames must be late without a break before the backlog is dropped. */
    private static final long LATE_WINDOW_NS = 250_000_000L;
    private static final double SMALLEST_LIMIT_MS = 50;

    private final String codecName;
    private final String mime;
    private final Output output;

    /** Guards everything down to the blank line. */
    private final Object lock = new Object();
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();
    private final ArrayDeque<Waiting> backlog = new ArrayDeque<>();
    /** When each frame arrived, until it is decoded. */
    private final HashMap<Long, Long> decoding = new HashMap<>();
    private boolean needKeyFrame;
    private long lastProgressNs;

    // Catching up; used on the decoder's thread only.
    private long lateSinceNs;
    private double limitMs;
    private long nextCatchUpNs;
    private long lastCatchUpNs;
    private int recentCatchUps;
    /** The shortest delay since the last catch-up. */
    private double bestDelayMs;

    private final ConcurrentHashMap<Long, Long> arrivals = new ConcurrentHashMap<>();
    private volatile Callback callback;
    private volatile MediaCodec codec;
    private volatile FramePacer pacer;
    private HandlerThread thread;
    private Surface boundSurface;
    private int boundGeneration;
    private volatile boolean broken;
    private volatile int width = 1280;
    private volatile int height = 720;

    SurfaceDecoder(String codecName, String mime, Output output) {
        this.codecName = codecName;
        this.mime = mime;
        this.output = output;
    }

    @Override
    public VideoCodecStatus initDecode(Settings settings, Callback cb) {
        callback = cb;
        if (settings.width > 0 && settings.height > 0) {
            width = settings.width;
            height = settings.height;
        }
        return VideoCodecStatus.OK;
    }

    /**
     * Never waits for the decoder. WebRTC keeps frames that arrive during a slow call and
     * plays every one of them later, so a single hiccup would delay the picture for good.
     *
     * NO_OUTPUT makes WebRTC skip to a new key frame and ask the PC for it. ERROR does too,
     * but also restarts the decoder, which takes long enough to cause the next hiccup.
     */
    @Override
    public VideoCodecStatus decode(EncodedImage image, DecodeInfo info) {
        final int generation = output.surfaceGeneration();
        final Surface surface = output.surface();
        if (surface == null || !surface.isValid()) {
            stop();
            return VideoCodecStatus.NO_OUTPUT;
        }
        if (codec != null && (broken || surface != boundSurface || generation != boundGeneration)) stop();
        final boolean keyFrame = image.frameType == EncodedImage.FrameType.VideoFrameKey;
        if (codec == null) {
            if (!keyFrame) return VideoCodecStatus.NO_OUTPUT;
            if (image.encodedWidth > 0 && image.encodedHeight > 0) {
                width = image.encodedWidth;
                height = image.encodedHeight;
            }
            if (!start(surface)) return VideoCodecStatus.ERROR;
            boundGeneration = generation;
        }
        final ByteBuffer source = image.buffer.duplicate();
        final byte[] data = new byte[source.remaining()];
        source.get(data);
        final long ptsUs = image.captureTimeNs / 1000;
        final long now = System.nanoTime();
        boolean stuck;
        synchronized (lock) {
            if (needKeyFrame && !keyFrame) return VideoCodecStatus.NO_OUTPUT;
            needKeyFrame = false;
            if (decoding.isEmpty()) lastProgressNs = now;
            stuck = now - lastProgressNs > STUCK_NS;
            decoding.put(ptsUs, now);
            backlog.add(new Waiting(data, ptsUs, keyFrame));
        }
        if (arrivals.size() > 256) arrivals.clear();
        arrivals.put(ptsUs, now);
        if (!stuck) stuck = !feed(codec);
        if (stuck) {
            Log.w(TAG, "decoder is stuck");
            stop();
            return VideoCodecStatus.ERROR;
        }
        return VideoCodecStatus.OK;
    }

    /** Hands waiting frames to the decoder as far as it takes them. */
    private boolean feed(MediaCodec mc) {
        synchronized (lock) {
            if (mc == null || mc != codec) return true;
            try {
                while (!backlog.isEmpty() && !freeInputs.isEmpty()) {
                    final Waiting next = backlog.poll();
                    final int index = freeInputs.poll();
                    final ByteBuffer input = mc.getInputBuffer(index);
                    if (input == null || input.capacity() < next.data.length) return false;
                    input.clear();
                    input.put(next.data);
                    mc.queueInputBuffer(index, 0, next.data.length, next.ptsUs,
                            next.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                }
                return true;
            } catch (IllegalStateException e) {
                Log.w(TAG, "decode failed", e);
                return false;
            }
        }
    }

    /**
     * Called with each frame's time from arrival to decoded. A decoder that only just keeps
     * up with the stream never works off a backlog by itself: if every frame has been late
     * for a while, drop what waits and continue from a new key frame.
     */
    private void watchDelay(long now, double delayMs) {
        final int fps = output.streamFps();
        final double usual = Math.max(SMALLEST_LIMIT_MS, fps > 0 ? 4500.0 / fps : 0);
        final double limit = Math.max(usual, limitMs);
        bestDelayMs = Math.min(bestDelayMs, delayMs);
        if (delayMs <= limit) {
            lateSinceNs = 0;
            return;
        }
        if (lateSinceNs == 0) lateSinceNs = now;
        if (now - lateSinceNs < LATE_WINDOW_NS || now < nextCatchUpNs) return;
        lateSinceNs = 0;
        if (lastCatchUpNs != 0 && bestDelayMs > limit) {
            // Not even starting over helped, so this delay is the decoder's own.
            limitMs = bestDelayMs * 1.5;
            return;
        }
        synchronized (lock) {
            for (Waiting w : backlog) decoding.remove(w.ptsUs);
            backlog.clear();
            needKeyFrame = true;
        }
        bestDelayMs = Double.MAX_VALUE;
        recentCatchUps = lastCatchUpNs != 0 && now - lastCatchUpNs < 20_000_000_000L ? recentCatchUps + 1 : 1;
        lastCatchUpNs = now;
        // 1, 2, then every 4 seconds: a key frame is large, and too many would hurt more than they help.
        nextCatchUpNs = now + (1_000_000_000L << Math.min(2, recentCatchUps - 1));
        output.caughtUp(recentCatchUps);
    }

    private MediaFormat format(boolean lowLatency) {
        final MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(4 * 1024 * 1024, width * height));
        final int fps = output.streamFps();
        // Without it Android assumes 30, and TVs tune their picture processing to it.
        if (fps > 0) format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        if (lowLatency) {
            // Unknown keys are ignored; these turn on the chips' low-delay modes.
            format.setInteger("low-latency", 1);
            format.setInteger("priority", 0);
            format.setInteger("operating-rate", 240);
            format.setInteger("vendor.low-latency.enable", 1);
            format.setInteger("vdec-lowlatency", 1);
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
        }
        return format;
    }

    private boolean start(Surface surface) {
        for (boolean lowLatency : new boolean[]{true, false}) {
            try {
                broken = false;
                lateSinceNs = 0;
                lastCatchUpNs = 0;
                limitMs = 0;
                final MediaCodec mc = MediaCodec.createByCodecName(codecName);
                codec = mc;
                thread = new HandlerThread("tailremote-decoder", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
                thread.start();
                final Handler handler = new Handler(thread.getLooper());
                final FramePacer frames = new FramePacer(mc, handler, output);
                pacer = frames;
                mc.setCallback(codecCallback(frames), handler);
                mc.setOnFrameRenderedListener((c, ptsUs, shownNs) -> {
                    frames.shown(ptsUs, shownNs);
                    final Long arrived = arrivals.remove(ptsUs);
                    if (arrived != null) output.frameDelay(ptsUs / 1000, shownNs, (shownNs - arrived) / 1e6);
                }, handler);
                askForFrameRate(surface);
                mc.configure(format(lowLatency), surface, null, 0);
                mc.start();
                synchronized (lock) {
                    lastProgressNs = System.nanoTime();
                }
                boundSurface = surface;
                output.videoSize(width, height);
                return true;
            } catch (IOException | IllegalStateException | IllegalArgumentException e) {
                Log.w(TAG, "could not start " + codecName + (lowLatency ? " with low latency" : ""), e);
                stop();
            }
        }
        return false;
    }

    /** Asks for a fast screen mode for the video itself; some TVs only listen to this. */
    private void askForFrameRate(Surface surface) {
        final int fps = output.streamFps();
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            // 0 withdraws an earlier wish.
            surface.setFrameRate(fps > 60 ? fps : 0, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS);
        } catch (RuntimeException e) {
            Log.w(TAG, "setFrameRate", e);
        }
    }

    private MediaCodec.Callback codecCallback(FramePacer frames) {
        return new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec mc, int index) {
                synchronized (lock) {
                    if (mc != codec) return;
                    freeInputs.add(index);
                }
                if (!feed(mc)) broken = true;
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                if (mc != codec) return;
                final long now = System.nanoTime();
                try {
                    if (info.size > 0) frames.show(index, info.presentationTimeUs, now);
                    else mc.releaseOutputBuffer(index, false);
                } catch (IllegalStateException e) {
                    return;
                }
                final Long arrived;
                synchronized (lock) {
                    arrived = decoding.remove(info.presentationTimeUs);
                    lastProgressNs = now;
                }
                if (arrived == null) return;
                watchDelay(now, (now - arrived) / 1e6);
                output.frameShown();
                final VideoFrame frame = new VideoFrame(new Shown(width, height), 0, info.presentationTimeUs * 1000);
                callback.onDecodedFrame(frame, null, null);
                frame.release();
            }

            @Override
            public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                Log.w(TAG, "decoder error", e);
                if (mc == codec) broken = true;
            }

            @Override
            public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                if (mc != codec) return;
                int w = format.getInteger(MediaFormat.KEY_WIDTH);
                int h = format.getInteger(MediaFormat.KEY_HEIGHT);
                if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
                    w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
                }
                if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
                    h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
                }
                width = w;
                height = h;
                output.videoSize(w, h);
            }
        };
    }

    private void stop() {
        final MediaCodec old = codec;
        synchronized (lock) {
            codec = null;
        }
        boundSurface = null;
        if (pacer != null) pacer.close();
        pacer = null;
        if (old != null) {
            try {
                old.stop();
            } catch (IllegalStateException ignored) {
                // Already failed; release it anyway.
            }
            old.release();
        }
        if (thread != null) {
            thread.quitSafely();
            // No frame may reach WebRTC after release(); wait for one already being delivered.
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        synchronized (lock) {
            freeInputs.clear();
            backlog.clear();
            decoding.clear();
            needKeyFrame = false;
        }
        arrivals.clear();
    }

    @Override
    public VideoCodecStatus release() {
        stop();
        return VideoCodecStatus.OK;
    }

    @Override
    public String getImplementationName() {
        return codecName;
    }

    /** A frame that is already on screen: only its size is meaningful. */
    private static final class Shown implements VideoFrame.Buffer {
        private final int width;
        private final int height;

        Shown(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public int getWidth() {
            return width;
        }

        @Override
        public int getHeight() {
            return height;
        }

        @Override
        public VideoFrame.I420Buffer toI420() {
            return JavaI420Buffer.allocate(width, height);
        }

        @Override
        public void retain() {
        }

        @Override
        public void release() {
        }

        @Override
        public VideoFrame.Buffer cropAndScale(int x, int y, int cropWidth, int cropHeight, int scaleWidth, int scaleHeight) {
            return new Shown(scaleWidth, scaleHeight);
        }
    }
}
