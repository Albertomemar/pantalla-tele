package com.alberto.pantallatele;

import android.annotation.TargetApi;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Captura el sonido de las apps (Android 10 o superior) y lo codifica en AAC. */
@TargetApi(29)
final class AudioPipe extends Thread {
    private static final int CHUNK = 1024 * 4; // 1024 muestras estereo de 16 bits
    private final AudioRecord record;
    private final MediaCodec codec;
    private final Hub hub;
    private final long epochNs;
    private volatile boolean running = true;

    @SuppressWarnings("MissingPermission")
    AudioPipe(MediaProjection projection, long epochNs, Hub hub) throws IOException {
        super("audio");
        this.hub = hub;
        this.epochNs = epochNs;
        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
        AudioFormat af = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Mux.AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
        record = new AudioRecord.Builder().setAudioFormat(af).setBufferSizeInBytes(CHUNK * 8)
                .setAudioPlaybackCaptureConfig(cfg).build();
        MediaCodec c = null;
        try {
            c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Mux.AUDIO_RATE, 2);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 160000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
            record.startRecording();
        } catch (IOException | RuntimeException e) {
            record.release();
            if (c != null) c.release();
            throw e;
        }
        codec = c;
    }

    @Override public void run() {
        byte[] pcm = new byte[CHUNK];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long start = System.nanoTime(), read = 0, sent = 0;
        long base = (start - epochNs) * Mux.AUDIO_RATE / 1000000000L;
        try {
            while (running) {
                int got = 0;
                while (running && got < CHUNK) {
                    int n = record.read(pcm, got, CHUNK - got, AudioRecord.READ_NON_BLOCKING);
                    if (n > 0) { got += n; continue; }
                    // Si no llega sonido, se rellena con silencio para que la imagen no espere.
                    long due = (System.nanoTime() - start) * Mux.AUDIO_RATE / 1000000000L;
                    if (due - read > Mux.AUDIO_RATE / 5) { Arrays.fill(pcm, got, CHUNK, (byte) 0); got = CHUNK; }
                    else Thread.sleep(5);
                }
                if (!running) break;
                read += 1024;
                int i = codec.dequeueInputBuffer(100000);
                if (i >= 0) {
                    ByteBuffer b = codec.getInputBuffer(i);
                    b.clear();
                    b.put(pcm);
                    codec.queueInputBuffer(i, 0, CHUNK, (read - 1024) * 1000000L / Mux.AUDIO_RATE, 0);
                }
                int o;
                while ((o = codec.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o < 0) continue;
                    ByteBuffer b = codec.getOutputBuffer(o);
                    byte[] d = new byte[info.size];
                    b.position(info.offset);
                    b.get(d);
                    codec.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) hub.setAudio(d);
                    else if (d.length > 0) hub.audio(d, base + 1024 * sent++);
                }
            }
        } catch (InterruptedException | IllegalStateException ignored) {
        } finally {
            try { record.stop(); } catch (IllegalStateException ignored) { }
            record.release();
            try { codec.stop(); } catch (IllegalStateException ignored) { }
            codec.release();
        }
    }

    void finish() {
        running = false;
        try { join(1000); } catch (InterruptedException ignored) { }
    }
}
