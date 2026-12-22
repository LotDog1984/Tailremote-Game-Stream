package com.tailremote.tv;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;

import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoDecoder;
import org.webrtc.VideoDecoderFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The device's hardware video decoders, and the WebRTC factory that uses them. */
final class HardwareCodecs implements VideoDecoderFactory {
    static final String H264 = "video/avc";
    static final String H265 = "video/hevc";
    static final String AV1 = "video/av01";

    private final SurfaceDecoder.Output output;

    HardwareCodecs(SurfaceDecoder.Output output) {
        this.output = output;
    }

    private static boolean isSoftware(MediaCodecInfo info) {
        final String name = info.getName().toLowerCase(Locale.ROOT);
        if (name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw.")) return true;
        return Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly();
    }

    /** The hardware decoder for a MIME type, or null. Low-latency variants are preferred. */
    static MediaCodecInfo find(String mime) {
        MediaCodecInfo found = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            final String name = info.getName().toLowerCase(Locale.ROOT);
            if (info.isEncoder() || isSoftware(info) || name.endsWith(".secure")) continue;
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase(mime)) continue;
                if (name.contains("low_latency") || name.contains("lowlatency") || name.contains("low-latency")) return info;
                if (found == null) found = info;
            }
        }
        return found;
    }

    private static boolean hasProfile(MediaCodecInfo info, String mime, int... wanted) {
        for (MediaCodecInfo.CodecProfileLevel pl : info.getCapabilitiesForType(mime).profileLevels) {
            for (int profile : wanted) {
                if (pl.profile == profile) return true;
            }
        }
        return false;
    }

    static boolean tenBit(String mime) {
        final MediaCodecInfo info = find(mime);
        if (info == null) return false;
        if (mime.equals(H265)) {
            return hasProfile(info, mime, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
        }
        if (mime.equals(AV1) && Build.VERSION.SDK_INT >= 29) {
            return hasProfile(info, mime, MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
                    MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10);
        }
        return false;
    }

    /** True when the hardware decoder handles this size at this frame rate. */
    static boolean supports(String mime, int width, int height, double fps) {
        final MediaCodecInfo info = find(mime);
        if (info == null) return false;
        final MediaCodecInfo.VideoCapabilities video = info.getCapabilitiesForType(mime).getVideoCapabilities();
        if (video == null) return true;
        // Decoders require even sizes, some a multiple of 8 or 16; round like the decoder will.
        final int w = align(width, video.getWidthAlignment());
        final int h = align(height, video.getHeightAlignment());
        if (!video.isSizeSupported(w, h)) return false;
        // Many TVs under-report what they can do, so allow some headroom over the listed rate.
        return video.getSupportedFrameRatesFor(w, h).getUpper() * 1.5 >= fps;
    }

    private static int align(int value, int alignment) {
        return alignment <= 1 ? value : (value + alignment - 1) / alignment * alignment;
    }

    private static VideoCodecInfo codec(String name, String... keyValues) {
        final Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) params.put(keyValues[i], keyValues[i + 1]);
        return new VideoCodecInfo(name, params, new ArrayList<>());
    }

    @Override
    public VideoCodecInfo[] getSupportedCodecs() {
        final List<VideoCodecInfo> codecs = new ArrayList<>();
        if (find(AV1) != null) codecs.add(codec("AV1", "profile", "0", "level-idx", "13", "tier", "0"));
        if (find(H265) != null) {
            codecs.add(codec("H265", "profile-id", "1", "tier-flag", "0", "level-id", "156", "tx-mode", "SRST"));
            if (tenBit(H265)) codecs.add(codec("H265", "profile-id", "2", "tier-flag", "0", "level-id", "156", "tx-mode", "SRST"));
        }
        if (find(H264) != null) {
            codecs.add(codec("H264", "profile-level-id", "640c34", "level-asymmetry-allowed", "1", "packetization-mode", "1"));
            codecs.add(codec("H264", "profile-level-id", "42e034", "level-asymmetry-allowed", "1", "packetization-mode", "1"));
        }
        return codecs.toArray(new VideoCodecInfo[0]);
    }

    @Override
    public VideoDecoder createDecoder(VideoCodecInfo info) {
        final String mime;
        switch (info.name.toUpperCase(Locale.ROOT)) {
            case "AV1": mime = AV1; break;
            case "H265": mime = H265; break;
            case "H264": mime = H264; break;
            default: return null;
        }
        final MediaCodecInfo decoder = find(mime);
        return decoder == null ? null : new SurfaceDecoder(decoder.getName(), mime, output);
    }
}
