package com.alberto.pantallatele;

import java.io.ByteArrayOutputStream;

/** Empaqueta H.264 y AAC en MP4 fragmentado, el formato que entienden los navegadores. Java puro. */
final class Mux {
    static final int VIDEO_SCALE = 1000000;
    static final int AUDIO_RATE = 48000;

    private Mux() {}

    static final class W {
        final ByteArrayOutputStream o = new ByteArrayOutputStream();
        W u8(int v) { o.write(v); return this; }
        W u16(int v) { return u8(v >> 8).u8(v); }
        W u32(long v) { return u16((int) (v >> 16)).u16((int) v); }
        W u64(long v) { return u32(v >>> 32).u32(v); }
        W zero(int n) { for (int i = 0; i < n; i++) o.write(0); return this; }
        W raw(byte[] b) { o.write(b, 0, b.length); return this; }
        W str(String s) { for (int i = 0; i < s.length(); i++) o.write(s.charAt(i)); return this; }
        byte[] get() { return o.toByteArray(); }
    }

    static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        W w = new W().u32(n).str(type);
        for (byte[] p : parts) w.raw(p);
        return w.get();
    }

    private static byte[] matrix() {
        return new W().u32(0x10000).zero(12).u32(0x10000).zero(12).u32(0x40000000).get();
    }

    private static byte[] init(boolean video, int scale, int w, int h, byte[] entry) {
        byte[] ftyp = box("ftyp", new W().str("iso5").u32(1).str("iso5").str("iso6").str("mp41").get());
        byte[] mvhd = box("mvhd", new W().zero(12).u32(1000).u32(0).u32(0x10000).u16(0x100).zero(10)
                .raw(matrix()).zero(24).u32(2).get());
        byte[] tkhd = box("tkhd", new W().u32(7).zero(8).u32(1).zero(4).zero(4).zero(8).zero(4)
                .u16(video ? 0 : 0x100).zero(2).raw(matrix()).u32((long) w << 16).u32((long) h << 16).get());
        byte[] mdhd = box("mdhd", new W().zero(12).u32(scale).u32(0).u16(0x55C4).u16(0).get());
        byte[] hdlr = box("hdlr", new W().zero(8).str(video ? "vide" : "soun").zero(12).str("h").u8(0).get());
        byte[] mh = video ? box("vmhd", new W().u32(1).zero(8).get()) : box("smhd", new W().zero(8).get());
        byte[] dinf = box("dinf", box("dref", new W().u32(0).u32(1).get(), box("url ", new W().u32(1).get())));
        byte[] stbl = box("stbl", box("stsd", new W().u32(0).u32(1).get(), entry),
                box("stts", new W().zero(8).get()), box("stsc", new W().zero(8).get()),
                box("stsz", new W().zero(12).get()), box("stco", new W().zero(8).get()));
        byte[] trak = box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", mh, dinf, stbl)));
        byte[] mvex = box("mvex", box("trex", new W().u32(0).u32(1).u32(1).zero(12).get()));
        byte[] moov = box("moov", mvhd, trak, mvex);
        return new W().raw(ftyp).raw(moov).get();
    }

    static byte[] videoInit(byte[] sps, byte[] pps, int w, int h) {
        byte[] avcc = box("avcC", new W().u8(1).u8(sps[1]).u8(sps[2]).u8(sps[3]).u8(0xFF).u8(0xE1)
                .u16(sps.length).raw(sps).u8(1).u16(pps.length).raw(pps).get());
        byte[] entry = box("avc1", new W().zero(6).u16(1).zero(16).u16(w).u16(h).u32(0x480000).u32(0x480000)
                .u32(0).u16(1).zero(32).u16(24).u16(0xFFFF).get(), avcc);
        return init(true, VIDEO_SCALE, w, h, entry);
    }

    static byte[] audioInit(byte[] asc) {
        int n = asc.length;
        byte[] esds = box("esds", new W().u32(0).u8(3).u8(23 + n).u16(1).u8(0)
                .u8(4).u8(15 + n).u8(0x40).u8(0x15).zero(3).u32(160000).u32(160000)
                .u8(5).u8(n).raw(asc).u8(6).u8(1).u8(2).get());
        byte[] entry = box("mp4a", new W().zero(6).u16(1).zero(8).u16(2).u16(16).u32(0)
                .u32((long) AUDIO_RATE << 16).get(), esds);
        return init(false, AUDIO_RATE, 0, 0, entry);
    }

    static byte[] fragment(long seq, long time, long duration, boolean key, byte[] data) {
        byte[] mfhd = box("mfhd", new W().u32(0).u32(seq).get());
        byte[] tfhd = box("tfhd", new W().u32(0x020000).u32(1).get());
        byte[] tfdt = box("tfdt", new W().u32(0x01000000).u64(time).get());
        int moofLen = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + 8 + 24;
        byte[] trun = box("trun", new W().u32(0x000701).u32(1).u32(moofLen + 8)
                .u32(duration).u32(data.length).u32(key ? 0x02000000 : 0x01010000).get());
        return new W().raw(box("moof", mfhd, box("traf", tfhd, tfdt, trun))).raw(box("mdat", data)).get();
    }

    /** Convierte los codigos de inicio (Annex B) en longitudes; quita SPS/PPS/AUD. */
    static byte[] toLengthPrefixed(byte[] d) {
        W w = new W();
        int i = startCode(d, 0);
        while (i >= 0) {
            int s = i + 3;
            int next = startCode(d, s);
            int e = next < 0 ? d.length : next;
            while (e > s && next >= 0 && d[e - 1] == 0) e--;
            if (e > s) {
                int t = d[s] & 31;
                if (t != 7 && t != 8 && t != 9) {
                    w.u32(e - s);
                    w.o.write(d, s, e - s);
                }
            }
            i = next;
        }
        return w.get();
    }

    static byte[] findNal(byte[] d, int type) {
        int i = startCode(d, 0);
        while (i >= 0) {
            int s = i + 3;
            int next = startCode(d, s);
            int e = next < 0 ? d.length : next;
            while (e > s && d[e - 1] == 0) e--;
            if (e > s && (d[s] & 31) == type) return java.util.Arrays.copyOfRange(d, s, e);
            i = next;
        }
        return null;
    }

    private static int startCode(byte[] d, int from) {
        for (int i = from; i + 2 < d.length; i++)
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
        return -1;
    }
}
