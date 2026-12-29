package com.alberto.pantallatele;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Mantiene la emision en marcha aunque se cambie de app. */
public class CaptureService extends Service {
    static final int PORT = 8080;
    static final String STOP = "parar";
    static volatile CaptureService current;
    static volatile String lastError;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile VideoPipe video;
    Hub hub;
    private GlPipe gl;
    private AudioPipe audio;
    private MediaProjection projection;
    private VirtualDisplay display;
    private PowerManager.WakeLock screenLock;
    private WifiManager.WifiLock wifiLock;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i == null || STOP.equals(i.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (current != null) return START_NOT_STICKY;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("tele", "Emisión a la tele",
                NotificationManager.IMPORTANCE_LOW));
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, notification("Emitiendo tu pantalla"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, notification("Emitiendo tu pantalla"));
        current = this;
        lastError = null;
        try {
            begin(i);
        } catch (IOException | RuntimeException e) {
            lastError = "No se ha podido empezar: " + e.getMessage();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private void begin(Intent i) throws IOException {
        Intent data = i.getParcelableExtra("data");
        projection = getSystemService(MediaProjectionManager.class)
                .getMediaProjection(i.getIntExtra("code", Activity.RESULT_CANCELED), data);
        if (projection == null) throw new IOException("falta el permiso de pantalla");
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, main);

        hub = new Hub(PORT, page(), new Hub.Events() {
            @Override public void needKeyframe() { VideoPipe v = video; if (v != null) v.keyframe(); }
            @Override public void changed() { main.post(CaptureService.this::refresh); }
        });
        hub.start();

        long epoch = System.nanoTime();
        if (Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try { audio = new AudioPipe(projection, epoch, hub); } catch (IOException | RuntimeException e) {
                lastError = "Sin sonido en este móvil: " + e.getMessage();
            }
        }
        // Formato de tele fijo: al girar el movil, Android encaja la imagen y no hay cortes.
        boolean hd = i.getBooleanExtra("hd", false);
        int w = hd ? 1920 : 1280, h = hd ? 1080 : 720;
        try {
            video = new VideoPipe(w, h, 30, hd ? 10000000 : 5000000, epoch, audio != null, hub);
        } catch (IOException | RuntimeException e) {
            if (!hd) throw e;
            w = 1280;
            h = 720;
            video = new VideoPipe(w, h, 30, 5000000, epoch, audio != null, hub);
        }
        gl = new GlPipe(w, h, 30, video.surface, hub);
        gl.start();
        Surface in = gl.awaitInput();
        display = projection.createVirtualDisplay("tele", w, h, hd ? 320 : 213,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, in, null, main);
        if (audio != null) audio.start();

        // Si la pantalla se apaga, la tele tambien: se mantiene encendida mientras se emite.
        screenLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "pantallatele:emision");
        screenLock.acquire(6 * 60 * 60 * 1000L);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pantallatele");
        wifiLock.acquire();
    }

    private byte[] page() throws IOException {
        try (InputStream in = getAssets().open("index.html")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    private void refresh() {
        if (current != this || hub == null) return;
        String t = hub.nextPending() != null ? "Una tele quiere conectarse. Toca para aceptar."
                : hub.viewers() > 0 ? "Se está viendo en la tele" : "Esperando a la tele";
        getSystemService(NotificationManager.class).notify(1, notification(t));
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CaptureService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "tele").setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(getString(R.string.app_name)).setContentText(text).setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Parar", stop).build()).build();
    }

    @Override public void onDestroy() {
        if (current == this) current = null;
        if (hub != null) hub.close();
        if (display != null) display.release();
        if (gl != null) gl.finish();
        if (audio != null) audio.finish();
        if (video != null) video.finish();
        if (projection != null) projection.stop();
        if (screenLock != null && screenLock.isHeld()) screenLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }
}
