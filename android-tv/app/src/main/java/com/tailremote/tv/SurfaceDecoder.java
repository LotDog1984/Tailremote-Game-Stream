package com.tailremote.tv;

import android.media.MediaCodec;
import android.media.MediaFormat;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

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

        /** A frame reached the screen this long after it was handed to the decoder. */
        void frameDelay(double milliseconds);
    }

    private final String codecName;
    private final String mime;
    private final Output output;
    private final LinkedBlockingDeque<Integer> freeInputs = new LinkedBlockingDeque<>();
    private final ConcurrentHashMap<Long, Long> pending = new ConcurrentHashMap<>();
    /** When each frame arrived, until it is on screen. */
    private final ConcurrentHashMap<Long, Long> arrivals = new ConcurrentHashMap<>();

    private volatile Callback callback;
    private volatile MediaCodec codec;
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

    @Override
    public VideoCodecStatus decode(EncodedImage image, DecodeInfo info) {
        final int generation = output.surfaceGeneration();
        final Surface surface = output.surface();
        if (surface == null || !surface.isValid()) {
            stop();
            return VideoCodecStatus.NO_OUTPUT;
        }
        if (codec != null && (broken || surface != boundSurface || generation != boundGeneration)) {
            stop();
            // Makes WebRTC ask the PC for a new key frame.
            return VideoCodecStatus.ERROR;
        }
        final boolean keyFrame = image.frameType == EncodedImage.FrameType.VideoFrameKey;
        if (codec == null) {
            // An error makes WebRTC ask the PC for a key frame (it limits how often).
            if (!keyFrame) return VideoCodecStatus.ERROR;
            if (image.encodedWidth > 0 && image.encodedHeight > 0) {
                width = image.encodedWidth;
                height = image.encodedHeight;
            }
            if (!start(surface)) return VideoCodecStatus.ERROR;
            boundGeneration = generation;
        }
        try {
            final Integer index = freeInputs.poll(100, TimeUnit.MILLISECONDS);
            if (index == null) {
                Log.w(TAG, "decoder is not taking input");
                stop();
                return VideoCodecStatus.ERROR;
            }
            final ByteBuffer input = codec.getInputBuffer(index);
            final ByteBuffer data = image.buffer.duplicate();
            final int size = data.remaining();
            if (input == null || input.capacity() < size) {
                stop();
                return VideoCodecStatus.ERROR;
            }
            input.clear();
            input.put(data);
            final long ptsUs = image.captureTimeNs / 1000;
            if (pending.size() > 64) pending.clear();
            pending.put(ptsUs, image.captureTimeNs);
            if (arrivals.size() > 256) arrivals.clear();
            arrivals.put(ptsUs, System.nanoTime());
            codec.queueInputBuffer(index, 0, size, ptsUs, keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            return VideoCodecStatus.OK;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return VideoCodecStatus.ERROR;
        } catch (IllegalStateException | MediaCodec.CryptoException e) {
            Log.w(TAG, "decode failed", e);
            stop();
            return VideoCodecStatus.ERROR;
        }
    }

    private MediaFormat format(boolean lowLatency) {
        final MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(4 * 1024 * 1024, width * height));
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
                freeInputs.clear();
                pending.clear();
                broken = false;
                codec = MediaCodec.createByCodecName(codecName);
                thread = new HandlerThread("tailremote-decoder");
                thread.start();
                codec.setCallback(codecCallback(), new Handler(thread.getLooper()));
                codec.setOnFrameRenderedListener((mc, ptsUs, shownNs) -> {
                    final Long arrived = arrivals.remove(ptsUs);
                    if (arrived != null) output.frameDelay((shownNs - arrived) / 1e6);
                }, new Handler(thread.getLooper()));
                codec.configure(format(lowLatency), surface, null, 0);
                codec.start();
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

    private MediaCodec.Callback codecCallback() {
        return new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec mc, int index) {
                if (mc == codec) freeInputs.add(index);
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                if (mc != codec) return;
                try {
                    // "Due now": the screen then skips to the newest finished frame. Without a time
                    // Android shows every frame in turn, so any hiccup stays as lasting delay.
                    if (info.size > 0) mc.releaseOutputBuffer(index, System.nanoTime());
                    else mc.releaseOutputBuffer(index, false);
                } catch (IllegalStateException e) {
                    return;
                }
                final Long captureNs = pending.remove(info.presentationTimeUs);
                if (captureNs == null) return;
                output.frameShown();
                final VideoFrame frame = new VideoFrame(new Shown(width, height), 0, captureNs);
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
        codec = null;
        boundSurface = null;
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
        freeInputs.clear();
        pending.clear();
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
