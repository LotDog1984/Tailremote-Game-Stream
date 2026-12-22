package com.tailremote.tv;

import android.content.Context;
import android.media.AudioAttributes;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsReport;
import org.webrtc.RtpCapabilities;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.AudioDeviceModule;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The stream's WebRTC connection, run by the app instead of the web page.
 *
 * The page (web/native-video.js) keeps doing everything it did before: menus,
 * input, signaling with the PC. Only the connection itself and the picture move
 * here, where the hardware decoder can draw straight to the screen.
 */
final class NativeRtc implements SurfaceDecoder.Output {
    private static final String TAG = "TailRemoteRtc";

    /** What the activity provides. */
    interface Screen {
        Surface videoSurface();

        int surfaceGeneration();

        void videoSize(int width, int height);

        /** Picks a display mode for this frame rate; exact = the person chose the rate. */
        void frameRate(int fps, boolean exact);

        float refreshRate();

        String appVersion();

        /** The screen's modes, for the diagnostics. */
        String displayModes();

        /** What controllers are on USB and how the app uses them, for the diagnostics. */
        String usbStatus();

        void retryUsb();
    }

    private final Context context;
    private final Screen screen;
    private final boolean enabled;
    private volatile WebView web;
    private PeerConnectionFactory factory;
    private List<RtpCapabilities.CodecCapability> videoCodecs;

    private PeerConnection pc;
    private int pcId = -1;
    private final Map<String, DataChannel> channels = new HashMap<>();
    private final java.util.Set<String> pageSent = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private RtpTransceiver video;
    private RtpTransceiver audio;
    private volatile AudioTrack audioTrack;
    private volatile boolean muted;
    private volatile boolean background;
    private volatile boolean firstFrameSent;

    /** The channel controllers use. Guarded by padLock, never taken on a WebRTC thread. */
    private final Object padLock = new Object();
    private DataChannel padChannel;
    private volatile boolean padsRequested;
    private volatile boolean padChannelOpen;
    private final PadLink pads = new PadLink(this::sendPad);

    NativeRtc(Context context, Screen screen, boolean enabled) {
        this.context = context.getApplicationContext();
        this.screen = screen;
        this.enabled = enabled;
    }

    PadLink pads() {
        return pads;
    }

    private void sendPad(byte[] packet) {
        synchronized (padLock) {
            if (padChannel == null || !padChannelOpen) return;
            padChannel.send(new DataChannel.Buffer(ByteBuffer.wrap(packet), true));
        }
    }

    private void updatePads() {
        pads.setOpen(padsRequested && padChannelOpen && !background);
    }

    void attach(WebView view) {
        web = view;
    }

    private PeerConnectionFactory factory() {
        if (factory != null) return factory;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                        // Decode frames as they arrive; the default waits 8 ms between them, too long above 120 fps.
                        .setFieldTrials("WebRTC-ZeroPlayoutDelay/min_pacing:0ms,max_decode_queue_size:2/")
                        .createInitializationOptions());
        // Play as game/media sound, in stereo (the default is the phone-call path).
        final AudioDeviceModule adm = JavaAudioDeviceModule.builder(context)
                .setUseStereoOutput(true)
                .setUseLowLatency(true)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .createAudioDeviceModule();
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoDecoderFactory(new HardwareCodecs(this))
                .createPeerConnectionFactory();
        adm.release();
        return factory;
    }

    // ---- SurfaceDecoder.Output ----

    @Override
    public Surface surface() {
        return screen.videoSurface();
    }

    @Override
    public int surfaceGeneration() {
        return screen.surfaceGeneration();
    }

    @Override
    public void videoSize(int width, int height) {
        screen.videoSize(width, height);
        emit(event("video-size", pcId, "width", width, "height", height));
    }

    @Override
    public void frameShown() {
        if (firstFrameSent) return;
        firstFrameSent = true;
        emit(event("first-frame", pcId));
    }

    private double delayTotal;
    private int delayCount;
    private double lastDelay = -1;
    private long shownCaptureMs;
    private long shownAtNs;
    private volatile int streamFps;
    private volatile int catchUps;
    private final Object delayLock = new Object();

    @Override
    public void frameDelay(long captureMs, long shownNs, double milliseconds) {
        if (milliseconds < 0 || milliseconds > 10000) return;
        synchronized (delayLock) {
            delayTotal += milliseconds;
            delayCount++;
            shownCaptureMs = captureMs;
            shownAtNs = shownNs;
        }
    }

    @Override
    public int streamFps() {
        return streamFps;
    }

    @Override
    public float screenHz() {
        return screen.refreshRate();
    }

    @Override
    public void caughtUp(int inARow) {
        catchUps++;
        // The page lowers the frame rate when once is not enough.
        emit(event("behind", pcId, "inARow", inARow, "screenHz", Math.round(screen.refreshRate())));
    }

    /** What this device adds: averages since the last call, or the last known ones. */
    private JSONObject delays() throws JSONException {
        final JSONObject o = new JSONObject().put("id", "tailremote-device").put("type", "tailremote-device")
                .put("screenHz", Math.round(screen.refreshRate()));
        synchronized (delayLock) {
            if (delayCount > 0) lastDelay = delayTotal / delayCount;
            if (lastDelay >= 0) o.put("toScreenMs", lastDelay);
            if (shownAtNs != 0) {
                // The page compares this with the PC's clock for the whole way from PC to TV.
                o.put("shownCaptureMs", shownCaptureMs);
                o.put("shownAt", System.currentTimeMillis() - (System.nanoTime() - shownAtNs) / 1e6);
            }
            delayTotal = 0;
            delayCount = 0;
        }
        final double pad = pads.takeDelay();
        if (pad >= 0) o.put("controllerMs", pad);
        o.put("catchUps", catchUps);
        o.put("app", screen.appVersion());
        o.put("usb", screen.usbStatus());
        o.put("modes", screen.displayModes());
        return o;
    }

    // ---- Page API (window.TailRemoteRtc) ----

    /** True where the app plays the video itself (TVs with a hardware H.264 or better decoder). */
    @JavascriptInterface
    public boolean available() {
        return enabled && HardwareCodecs.find(HardwareCodecs.H264) != null;
    }

    /** The video codecs the connection can receive, for the offer's preference order. */
    @JavascriptInterface
    public synchronized String capabilities() {
        final JSONArray out = new JSONArray();
        try {
            videoCodecs = factory().getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs;
            for (int i = 0; i < videoCodecs.size(); i++) {
                final RtpCapabilities.CodecCapability c = videoCodecs.get(i);
                final StringBuilder fmtp = new StringBuilder();
                for (Map.Entry<String, String> p : c.parameters.entrySet()) {
                    if (fmtp.length() > 0) fmtp.append(';');
                    fmtp.append(p.getKey()).append('=').append(p.getValue());
                }
                out.put(new JSONObject()
                        .put("index", i)
                        .put("mimeType", c.mimeType)
                        .put("clockRate", c.clockRate)
                        .put("sdpFmtpLine", fmtp.toString()));
            }
        } catch (Exception e) {
            Log.w(TAG, "capabilities", e);
        }
        return out.toString();
    }

    @JavascriptInterface
    public boolean supports(String mime, int width, int height, double fps, boolean tenBit) {
        final String type = mime.equalsIgnoreCase("video/av1") ? HardwareCodecs.AV1
                : mime.equalsIgnoreCase("video/h265") || mime.equalsIgnoreCase("video/hevc") ? HardwareCodecs.H265
                : mime.equalsIgnoreCase("video/h264") ? HardwareCodecs.H264 : null;
        if (type == null) return false;
        if (tenBit && !HardwareCodecs.tenBit(type)) return false;
        return HardwareCodecs.supports(type, width, height, fps);
    }

    @JavascriptInterface
    public synchronized boolean create(int id) {
        closeLocked();
        try {
            final PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(Collections.emptyList());
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            pcId = id;
            firstFrameSent = false;
            catchUps = 0;
            pc = factory().createPeerConnection(config, new Observer(id));
            return pc != null;
        } catch (RuntimeException e) {
            Log.w(TAG, "create", e);
            return false;
        }
    }

    @JavascriptInterface
    public synchronized void createChannel(int id, String label, boolean ordered, int maxRetransmits) {
        if (pc == null || id != pcId) return;
        final DataChannel.Init init = new DataChannel.Init();
        init.ordered = ordered;
        if (maxRetransmits >= 0) init.maxRetransmits = maxRetransmits;
        final DataChannel channel = pc.createDataChannel(label, init);
        if (channel == null) return;
        channels.put(label, channel);
        pageSent.remove(label);
        if (label.equals("mouse")) {
            synchronized (padLock) {
                padChannel = channel;
            }
        }
        channel.registerObserver(new DataChannel.Observer() {
            @Override
            public void onBufferedAmountChange(long previous) {
                // Only when the page itself sent something: controller packets go out hundreds of
                // times a second, and telling the page about each one would clog the thread that
                // delivers the controller's own events.
                if (!pageSent.contains(label)) return;
                final long now = channel.bufferedAmount();
                if (now != 0) return;
                pageSent.remove(label);
                if (previous > 0) emit(event("channel-drained", id, "label", label));
            }

            @Override
            public void onStateChange() {
                final DataChannel.State state = channel.state();
                if (label.equals("mouse")) {
                    padChannelOpen = state == DataChannel.State.OPEN;
                    updatePads();
                }
                emit(event("channel-state", id, "label", label, "state", state.name().toLowerCase()));
            }

            @Override
            public void onMessage(DataChannel.Buffer buffer) {
                final byte[] data = new byte[buffer.data.remaining()];
                buffer.data.get(data);
                emit(event("message", id, "label", label, "binary", buffer.binary,
                        "data", buffer.binary ? Base64.encodeToString(data, Base64.NO_WRAP)
                                : new String(data, StandardCharsets.UTF_8)));
            }
        });
    }

    @JavascriptInterface
    public synchronized void createOffer(int id, int request, boolean withAudio, String codecOrder) {
        if (pc == null || id != pcId) {
            fail(id, request, "connection closed");
            return;
        }
        try {
            if (video == null) {
                video = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                        new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));
            }
            if (audio == null && withAudio) {
                audio = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                        new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));
            }
            final JSONArray order = new JSONArray(codecOrder);
            if (order.length() > 0 && videoCodecs != null) {
                final List<RtpCapabilities.CodecCapability> preferred = new ArrayList<>();
                for (int i = 0; i < order.length(); i++) {
                    final int index = order.getInt(i);
                    if (index >= 0 && index < videoCodecs.size()) preferred.add(videoCodecs.get(index));
                }
                video.setCodecPreferences(preferred);
            }
            pc.createOffer(sdp(id, request), new MediaConstraints());
        } catch (Exception e) {
            fail(id, request, String.valueOf(e.getMessage()));
        }
    }

    @JavascriptInterface
    public synchronized void setLocalDescription(int id, int request, String sdp) {
        if (pc == null || id != pcId) {
            fail(id, request, "connection closed");
            return;
        }
        pc.setLocalDescription(sdp(id, request), new SessionDescription(SessionDescription.Type.OFFER, sdp));
    }

    @JavascriptInterface
    public synchronized void setRemoteDescription(int id, int request, String sdp) {
        if (pc == null || id != pcId) {
            fail(id, request, "connection closed");
            return;
        }
        pc.setRemoteDescription(sdp(id, request), new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }

    @JavascriptInterface
    public synchronized boolean send(int id, String label, String data, boolean binary) {
        final DataChannel channel = id == pcId ? channels.get(label) : null;
        if (channel == null || channel.state() != DataChannel.State.OPEN) return false;
        final byte[] bytes = binary ? Base64.decode(data, Base64.NO_WRAP) : data.getBytes(StandardCharsets.UTF_8);
        pageSent.add(label);
        return channel.send(new DataChannel.Buffer(ByteBuffer.wrap(bytes), binary));
    }

    @JavascriptInterface
    public synchronized double bufferedAmount(int id, String label) {
        final DataChannel channel = id == pcId ? channels.get(label) : null;
        return channel == null ? 0 : channel.bufferedAmount();
    }

    @JavascriptInterface
    public synchronized void getStats(int id, int request) {
        if (pc == null || id != pcId) {
            fail(id, request, "connection closed");
            return;
        }
        pc.getStats((RTCStatsReport report) -> {
            try {
                final JSONArray out = new JSONArray();
                for (RTCStats stats : report.getStatsMap().values()) {
                    final JSONObject o = new JSONObject();
                    for (Map.Entry<String, Object> m : stats.getMembers().entrySet()) o.put(m.getKey(), json(m.getValue()));
                    o.put("id", stats.getId());
                    o.put("type", stats.getType());
                    o.put("timestamp", stats.getTimestampUs() / 1000);
                    out.put(o);
                }
                out.put(delays());
                emit(event("result", id, "request", request, "ok", true, "stats", out));
            } catch (JSONException e) {
                fail(id, request, String.valueOf(e.getMessage()));
            }
        });
    }

    /**
     * From here on the app sends controller input for this connection itself; the
     * page only shows notes about it. Older pages never call this and keep sending.
     */
    @JavascriptInterface
    public synchronized boolean startPads(int id) {
        if (pc == null || id != pcId) return false;
        padsRequested = true;
        updatePads();
        return true;
    }

    @JavascriptInterface
    public void setFrameRate(int fps, boolean exact) {
        streamFps = fps;
        screen.frameRate(fps, exact);
    }

    /** Asks again for a USB controller the person refused earlier. */
    @JavascriptInterface
    public void retryUsb() {
        screen.retryUsb();
    }

    @JavascriptInterface
    public synchronized void setMuted(boolean value) {
        muted = value;
        if (audioTrack != null) audioTrack.setVolume(muted || background ? 0 : 1);
    }

    @JavascriptInterface
    public synchronized void close(int id) {
        if (id == pcId) closeLocked();
    }

    /** Silences the stream while the app is not on screen. */
    synchronized void setBackground(boolean value) {
        background = value;
        if (audioTrack != null) audioTrack.setVolume(muted || background ? 0 : 1);
        updatePads();
    }

    synchronized void closeAll() {
        closeLocked();
    }

    private void closeLocked() {
        final PeerConnection old = pc;
        pc = null;
        pcId = -1;
        video = null;
        audio = null;
        audioTrack = null;
        padsRequested = false;
        padChannelOpen = false;
        updatePads();
        synchronized (padLock) {
            padChannel = null;
        }
        for (DataChannel channel : channels.values()) {
            channel.unregisterObserver();
            channel.close();
            channel.dispose();
        }
        channels.clear();
        if (old != null) old.dispose();
    }

    // ---- helpers ----

    private static Object json(Object value) throws JSONException {
        if (value instanceof BigInteger) return ((BigInteger) value).doubleValue();
        if (value instanceof Double && !Double.isFinite((Double) value)) return JSONObject.NULL;
        if (value instanceof Map) {
            final JSONObject o = new JSONObject();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) o.put(String.valueOf(e.getKey()), json(e.getValue()));
            return o;
        }
        if (value instanceof Object[]) {
            final JSONArray a = new JSONArray();
            for (Object item : (Object[]) value) a.put(json(item));
            return a;
        }
        return value;
    }

    private static JSONObject event(String type, int id, Object... keyValues) {
        final JSONObject o = new JSONObject();
        try {
            o.put("type", type);
            o.put("pc", id);
            for (int i = 0; i + 1 < keyValues.length; i += 2) o.put((String) keyValues[i], keyValues[i + 1]);
        } catch (JSONException e) {
            Log.w(TAG, "event", e);
        }
        return o;
    }

    private void emit(JSONObject event) {
        final WebView view = web;
        if (view == null) return;
        final String script = "window.__tailremoteRtc&&window.__tailremoteRtc(" + event + ")";
        view.post(() -> {
            if (view == web) view.evaluateJavascript(script, null);
        });
    }

    private void fail(int id, int request, String error) {
        emit(event("result", id, "request", request, "ok", false, "error", error));
    }

    private SdpObserver sdp(int id, int request) {
        return new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription description) {
                emit(event("result", id, "request", request, "ok", true, "sdp", description.description));
            }

            @Override
            public void onSetSuccess() {
                emit(event("result", id, "request", request, "ok", true));
            }

            @Override
            public void onCreateFailure(String error) {
                fail(id, request, error);
            }

            @Override
            public void onSetFailure(String error) {
                fail(id, request, error);
            }
        };
    }

    private final class Observer implements PeerConnection.Observer {
        private final int id;

        Observer(int id) {
            this.id = id;
        }

        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            emit(event("connection", id, "state", state.name().toLowerCase()));
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
            emit(event("ice", id, "state", state.name().toLowerCase()));
        }

        @Override
        public void onTrack(RtpTransceiver transceiver) {
            final MediaStreamTrack track = transceiver.getReceiver().track();
            if (track == null) return;
            // No lock here: this runs on WebRTC's signaling thread, which the locked calls wait for.
            if (track instanceof AudioTrack) {
                audioTrack = (AudioTrack) track;
                ((AudioTrack) track).setVolume(muted || background ? 0 : 1);
            }
            emit(event("track", id, "kind", track.kind()));
        }

        @Override
        public void onSignalingChange(PeerConnection.SignalingState state) {
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
        }

        @Override
        public void onIceCandidate(IceCandidate candidate) {
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {
        }

        @Override
        public void onAddStream(MediaStream stream) {
        }

        @Override
        public void onRemoveStream(MediaStream stream) {
        }

        @Override
        public void onDataChannel(DataChannel channel) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }
    }
}
