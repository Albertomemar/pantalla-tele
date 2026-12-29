package com.alberto.pantallatele;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Servidor local: sirve la pagina del visor y reparte video y sonido a las teles autorizadas. Java puro. */
final class Hub {
    interface Events {
        void needKeyframe();
        void changed();
    }

    static final int CONFIG = 0, VIDEO_INIT = 1, AUDIO_INIT = 2, VIDEO = 3, AUDIO = 4;
    private static final int MAX_BYTES = 3 * 1024 * 1024;
    private static final int MAX_CONNECTIONS = 24;

    private final byte[] page;
    private final Events events;
    private final ServerSocket server;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final Set<Socket> sockets = java.util.Collections.synchronizedSet(new java.util.HashSet<Socket>());
    private final Set<String> allowed = new LinkedHashSet<>();
    private final Set<String> blocked = new LinkedHashSet<>();
    private final Set<String> pending = new LinkedHashSet<>();
    private final AtomicInteger jpegClients = new AtomicInteger();
    private volatile boolean running = true;
    private volatile byte[] config, videoInit, audioInit;
    private byte[] heldVideo;
    private long heldPts;
    private boolean heldKey;
    private long seq = 1;
    private final Object jpegLock = new Object();
    private byte[] jpeg;
    private long jpegId;

    Hub(int port, byte[] page, Events events) throws IOException {
        this.page = page;
        this.events = events;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
    }

    void start() {
        Thread t = new Thread(this::acceptLoop, "hub");
        t.setDaemon(true);
        t.start();
    }

    void close() {
        running = false;
        try { server.close(); } catch (IOException ignored) { }
        synchronized (sockets) { for (Socket s : sockets) quiet(s); }
        synchronized (this) { notifyAll(); }
        synchronized (jpegLock) { jpegLock.notifyAll(); }
    }

    // ---- permisos ----
    synchronized String nextPending() { return pending.isEmpty() ? null : pending.iterator().next(); }

    synchronized void decide(String ip, boolean ok) {
        pending.remove(ip);
        (ok ? allowed : blocked).add(ip);
        notifyAll();
    }

    /** Espera a que el usuario acepte esta tele en el movil. */
    private boolean authorize(String ip, Socket s) throws IOException {
        boolean added;
        synchronized (this) {
            if (allowed.contains(ip)) return true;
            if (blocked.contains(ip)) return false;
            added = pending.add(ip);
        }
        if (added) events.changed();
        long end = System.currentTimeMillis() + 120000;
        boolean ok;
        synchronized (this) {
            while (running && !allowed.contains(ip) && !blocked.contains(ip)) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                try { wait(left); } catch (InterruptedException e) { break; }
            }
            ok = running && allowed.contains(ip);
            pending.remove(ip);
        }
        events.changed();
        return ok;
    }

    int viewers() {
        Set<String> ips = new LinkedHashSet<>();
        for (Client c : clients) ips.add(c.ip);
        return ips.size() + (clients.isEmpty() && jpegClients.get() > 0 ? 1 : 0);
    }

    boolean wantsJpeg() { return jpegClients.get() > 0; }

    // ---- entrada desde los codificadores ----
    void setVideo(byte[] sps, byte[] pps, int w, int h, boolean hasAudio) {
        String codec = String.format(Locale.ROOT, "avc1.%02X%02X%02X", sps[1] & 255, sps[2] & 255, sps[3] & 255);
        config = msg(CONFIG, ("{\"video\":\"" + codec + "\",\"audio\":" + hasAudio + "}")
                .getBytes(StandardCharsets.UTF_8));
        videoInit = msg(VIDEO_INIT, Mux.videoInit(sps, pps, w, h));
    }

    void setAudio(byte[] asc) { audioInit = msg(AUDIO_INIT, Mux.audioInit(asc)); }

    /** Se retiene un fotograma para conocer su duracion exacta y no dejar huecos. */
    synchronized void video(byte[] annexB, long ptsUs, boolean key) {
        if (heldVideo != null) {
            long dur = Math.max(1, ptsUs - heldPts);
            byte[] m = msg(VIDEO, Mux.fragment(seq++, heldPts, dur, heldKey, heldVideo));
            boolean need = false;
            for (Client c : clients) need |= c.offerVideo(m, heldKey);
            if (need) events.needKeyframe();
        }
        heldVideo = Mux.toLengthPrefixed(annexB);
        heldPts = ptsUs;
        heldKey = key;
    }

    synchronized void audio(byte[] aac, long timeSamples) {
        byte[] m = msg(AUDIO, Mux.fragment(seq++, timeSamples, 1024, true, aac));
        for (Client c : clients) c.offerAudio(m);
    }

    void jpeg(byte[] data) {
        synchronized (jpegLock) { jpeg = data; jpegId++; jpegLock.notifyAll(); }
    }

    private static byte[] msg(int type, byte[] body) {
        byte[] r = new byte[body.length + 1];
        r[0] = (byte) type;
        System.arraycopy(body, 0, r, 1, body.length);
        return r;
    }

    // ---- red ----
    private void acceptLoop() {
        while (running) {
            Socket s;
            try { s = server.accept(); } catch (IOException e) {
                if (!running) return;
                continue;
            }
            if (sockets.size() >= MAX_CONNECTIONS) { quiet(s); continue; }
            sockets.add(s);
            Thread t = new Thread(() -> {
                try { handle(s); } catch (IOException | RuntimeException ignored) {
                } finally { quiet(s); sockets.remove(s); }
            }, "conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handle(Socket s) throws IOException {
        s.setTcpNoDelay(true);
        s.setSoTimeout(15000);
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        String first = line(in);
        String[] req = first.split(" ");
        if (req.length < 2) return;
        Map<String, String> h = new HashMap<>();
        for (int i = 0; i < 100; i++) {
            String l = line(in);
            if (l.isEmpty()) break;
            int c = l.indexOf(':');
            if (c > 0) h.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
        }
        String path = req[1];
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String ip = s.getInetAddress().getHostAddress();
        if (!req[0].equals("GET")) { reply(out, "405 Method Not Allowed", "text/plain", new byte[0]); return; }
        if (path.equals("/")) reply(out, "200 OK", "text/html; charset=utf-8", page);
        else if (path.equals("/ws")) webSocket(s, in, out, h, ip);
        else if (path.equals("/mjpeg")) mjpeg(s, out, h, ip);
        else reply(out, "404 Not Found", "text/plain", "No existe".getBytes(StandardCharsets.UTF_8));
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("cabecera demasiado larga");
        }
        if (c < 0 && b.size() == 0) throw new IOException("fin");
        return b.toString("UTF-8");
    }

    private static void reply(OutputStream out, String status, String type, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private void webSocket(Socket s, InputStream in, OutputStream out, Map<String, String> h, String ip)
            throws IOException {
        String key = h.get("sec-websocket-key"), origin = h.get("origin"), host = h.get("host");
        // Impide que otra web abierta en la tele lea la pantalla.
        if (key == null || host == null || (origin != null && !origin.equals("http://" + host))) {
            reply(out, "403 Forbidden", "text/plain", new byte[0]);
            return;
        }
        String accept;
        try {
            accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        frame(out, 1, "espera".getBytes(StandardCharsets.UTF_8));
        if (!authorize(ip, s)) {
            frame(out, 1, "no".getBytes(StandardCharsets.UTF_8));
            return;
        }
        frame(out, 1, "ok".getBytes(StandardCharsets.UTF_8));
        s.setSoTimeout(0);
        Client c = new Client(ip, s, out);
        clients.add(c);
        events.changed();
        events.needKeyframe();
        Thread w = new Thread(c::writeLoop, "ws-out");
        w.setDaemon(true);
        w.start();
        try {
            byte[] skip = new byte[1024];
            while (in.read(skip) >= 0) { /* la tele no envia nada util */ }
        } finally {
            c.stop();
            clients.remove(c);
            events.changed();
        }
    }

    private static void frame(OutputStream out, int op, byte[] d) throws IOException {
        Mux.W w = new Mux.W().u8(0x80 | op);
        if (d.length < 126) w.u8(d.length);
        else if (d.length < 65536) w.u8(126).u16(d.length);
        else w.u8(127).u64(d.length);
        w.raw(d);
        out.write(w.get());
        out.flush();
    }

    private void mjpeg(Socket s, OutputStream out, Map<String, String> h, String ip) throws IOException {
        String referer = h.get("referer"), host = h.get("host");
        if (host == null || (referer != null && !referer.startsWith("http://" + host + "/"))) {
            reply(out, "403 Forbidden", "text/plain", new byte[0]);
            return;
        }
        if (!authorize(ip, s)) { reply(out, "403 Forbidden", "text/plain", new byte[0]); return; }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=f\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        jpegClients.incrementAndGet();
        events.changed();
        try {
            long last = 0;
            while (running) {
                byte[] j;
                synchronized (jpegLock) {
                    while (running && (jpeg == null || jpegId == last)) {
                        try { jpegLock.wait(1000); } catch (InterruptedException e) { return; }
                    }
                    j = jpeg;
                    last = jpegId;
                }
                if (!running || j == null) return;
                out.write(("--f\r\nContent-Type: image/jpeg\r\nContent-Length: " + j.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(j);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } finally {
            jpegClients.decrementAndGet();
            events.changed();
        }
    }

    private static void quiet(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    private final class Client {
        final String ip;
        final Socket socket;
        final OutputStream out;
        private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        private int bytes;
        private boolean started, open = true, needKey = true;

        Client(String ip, Socket socket, OutputStream out) { this.ip = ip; this.socket = socket; this.out = out; }

        /** Devuelve true si hace falta pedir un fotograma clave. */
        synchronized boolean offerVideo(byte[] m, boolean key) {
            if (!open) return false;
            if (!started) {
                if (!key || videoInit == null) return false;
                add(config);
                add(videoInit);
                if (audioInit != null) add(audioInit);
                started = true;
            }
            if (bytes > MAX_BYTES) { // la red no da abasto: se descarta el retraso
                queue.clear();
                bytes = 0;
                needKey = true;
                if (!key) return true;
            }
            if (needKey && !key) return false;
            needKey = false;
            add(m);
            return false;
        }

        synchronized void offerAudio(byte[] m) { if (open && started && bytes <= MAX_BYTES) add(m); }

        private void add(byte[] m) { queue.add(m); bytes += m.length; notifyAll(); }

        synchronized void stop() { open = false; notifyAll(); quiet(socket); }

        void writeLoop() {
            try {
                while (true) {
                    byte[] m;
                    synchronized (this) {
                        while (open && queue.isEmpty()) wait();
                        if (!open) return;
                        m = queue.poll();
                        bytes -= m.length;
                    }
                    frame(out, 2, m);
                }
            } catch (IOException | InterruptedException e) { stop(); }
        }
    }
}
