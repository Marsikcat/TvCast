package com.neon.tvcast;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;
import java.io.IOException;

final class VideoEncoder implements AutoCloseable {
    final MediaCodec codec;
    final Surface surface;
    final int width;
    final int height;
    final int fps;
    private boolean closed;

    private VideoEncoder(MediaCodec codec, Surface surface, int width, int height, int fps) {
        this.codec = codec;
        this.surface = surface;
        this.width = width;
        this.height = height;
        this.fps = fps;
    }

    static VideoEncoder open(int displayWidth, int displayHeight, int reduction) throws IOException {
        if (displayWidth < 64 || displayHeight < 64) throw new IOException("Недопустимый размер экрана");
        boolean landscape = displayWidth >= displayHeight;
        int[][] modes = {
                { 1920, 1080, 60 }, { 1280, 720, 60 },
                { 1920, 1080, 30 }, { 1280, 720, 30 }, { 1280, 720, 24 }
        };
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (int pass = 0; pass <= 1; pass++) {
            for (int[] mode : modes) {
                if (reduction > 0 && mode[0] > 1280) continue;
                if (reduction >= 2 && mode[2] > 30) continue;
                int maxWidth = landscape ? mode[0] : mode[1];
                int maxHeight = landscape ? mode[1] : (reduction > 0 ? 960 : 1088);
                double scale = Math.min(1d, Math.min((double) maxWidth / displayWidth,
                        (double) maxHeight / displayHeight));
                for (MediaCodecInfo info : codecs) {
                    if (!info.isEncoder()) continue;
                    String name = info.getName();
                    boolean software = Build.VERSION.SDK_INT >= 29 ? info.isSoftwareOnly()
                            : name.startsWith("OMX.google.") || name.startsWith("c2.android.");
                    if (software != (pass == 1)) continue;
                    MediaCodecInfo.VideoCapabilities video;
                    try {
                        video = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                                .getVideoCapabilities();
                    } catch (IllegalArgumentException notAvc) {
                        continue;
                    }
                    int wAlign = Math.max(2, video.getWidthAlignment());
                    int hAlign = Math.max(2, video.getHeightAlignment());
                    int width = (int) (displayWidth * scale) / wAlign * wAlign;
                    int height = (int) (displayHeight * scale) / hAlign * hAlign;
                    int fps = mode[2];
                    if (!Wire.validAvSize(width, height, fps)
                            || !video.areSizeAndRateSupported(width, height, fps)) continue;
                    VideoEncoder started = tryStart(name, width, height, fps);
                    if (started != null) return started;
                }
            }
        }
        throw new IOException("Подходящий H.264-кодировщик недоступен");
    }

    private static VideoEncoder tryStart(String name, int width, int height, int fps) {
        MediaCodec codec = null;
        Surface surface = null;
        try {
            boolean fullHD = width * height > 1280 * 720;
            int level = fullHD
                    ? (fps == 60 ? MediaCodecInfo.CodecProfileLevel.AVCLevel42
                                : MediaCodecInfo.CodecProfileLevel.AVCLevel4)
                    : (fps == 60 ? MediaCodecInfo.CodecProfileLevel.AVCLevel32
                                : MediaCodecInfo.CodecProfileLevel.AVCLevel31);
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate(width, height, fps));
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            format.setInteger(MediaFormat.KEY_LEVEL, level);
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250000);
            if (Build.VERSION.SDK_INT >= 29) format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
            codec = MediaCodec.createByCodecName(name);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            Log.i("TvCastPhone", name + " " + width + "x" + height + " @" + fps);
            return new VideoEncoder(codec, surface, width, height, fps);
        } catch (IOException | RuntimeException error) {
            if (surface != null) surface.release();
            if (codec != null) codec.release();
            Log.d("TvCastPhone", "Encoder rejected " + name + " " + width + "x" + height + " @" + fps);
            return null;
        }
    }

    private static int bitrate(int width, int height, int fps) {
        int target = (int) (width * (long) height * fps / 15);
        return Math.min(6500000, Math.max(1200000, target));
    }

    boolean limitRate(boolean limited) {
        int target = bitrate(width, height, fps);
        Bundle params = new Bundle();
        params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, limited ? target * 3 / 4 : target);
        try {
            codec.setParameters(params);
            return true;
        } catch (IllegalArgumentException | IllegalStateException unsupported) {
            Log.i("TvCastPhone", "Runtime bitrate unavailable");
            return false;
        }
    }

    void requestSync() {
        Bundle params = new Bundle();
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            codec.setParameters(params);
        } catch (IllegalStateException | IllegalArgumentException unsupported) {
            Log.d("TvCastPhone", "Waiting for periodic IDR");
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        surface.release();
        codec.release();
    }
}
