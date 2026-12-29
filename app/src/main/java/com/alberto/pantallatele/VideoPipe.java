package com.alberto.pantallatele;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Codifica la pantalla en H.264 y la pasa al servidor. */
final class VideoPipe {
    final Surface surface;
    private final MediaCodec codec;
    private final Hub hub;
    private final int width, height;
    private final long epochNs;
    private final boolean audio;
    private volatile boolean running = true;
    private final Thread thread;

    VideoPipe(int width, int height, int fps, int bitrate, long epochNs, boolean audio, Hub hub) throws IOException {
        this.width = width;
        this.height = height;
        this.epochNs = epochNs;
        this.audio = audio;
        this.hub = hub;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = c.createInputSurface();
            c.start();
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
        codec = c;
        thread = new Thread(this::drain, "video");
        thread.start();
    }

    void keyframe() {
        if (!running) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        } catch (IllegalStateException ignored) { }
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean known = false;
        try {
            while (running) {
                int i = codec.dequeueOutputBuffer(info, 100000);
                if (i < 0) continue;
                ByteBuffer b = codec.getOutputBuffer(i);
                byte[] d = new byte[info.size];
                b.position(info.offset);
                b.get(d);
                codec.releaseOutputBuffer(i, false);
                if (!known) {
                    byte[] sps = Mux.findNal(d, 7), pps = Mux.findNal(d, 8);
                    if (sps != null && pps != null) {
                        hub.setVideo(sps, pps, width, height, audio);
                        known = true;
                    }
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size == 0) continue;
                hub.video(d, info.presentationTimeUs - epochNs / 1000,
                        (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
            }
        } catch (IllegalStateException ignored) { }
    }

    void finish() {
        running = false;
        try { thread.join(1000); } catch (InterruptedException ignored) { }
        try { codec.stop(); } catch (IllegalStateException ignored) { }
        codec.release();
        surface.release();
    }
}
