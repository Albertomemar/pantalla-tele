package com.alberto.pantallatele;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {
    private static final int MORADO = 0xFF5B2BBF, TEXTO = 0xFF1D1530, SUAVE = 0xFF625A73;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout idle, active, ask;
    private TextView error, address, status, askText;
    private CheckBox hd;
    private String asking;
    private final Runnable tick = new Runnable() {
        @Override public void run() { update(); handler.postDelayed(this, 400); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = column();
        root.setPadding(dp(24), dp(32), dp(24), dp(24));
        root.addView(text("Pantalla a la tele", 28, TEXTO, true));

        idle = column();
        idle.addView(text("Lo que veas en el móvil se verá en la tele. Los dos tienen que estar en la misma WiFi.", 17, SUAVE, false));
        hd = new CheckBox(this);
        hd.setText("Más nitidez (1080p, necesita buena WiFi)");
        hd.setTextSize(16);
        hd.setMinHeight(dp(48));
        idle.addView(hd, spaced(20));
        idle.addView(button("Empezar", true, v -> askPermissions()), spaced(12));
        idle.addView(text("¿Tu tele admite conexión directa?", 18, TEXTO, true), spaced(36));
        idle.addView(text("Con Chromecast, Google TV o Miracast puedes conectar sin abrir nada en la tele.", 16, SUAVE, false));
        idle.addView(button("Buscar tele", false, v -> openCast()), spaced(12));
        root.addView(idle);

        active = column();
        active.addView(text("1. Abre el navegador de internet de la tele.\n2. Escribe esta dirección:", 17, SUAVE, false));
        address = text("", 27, MORADO, true);
        address.setTextIsSelectable(true);
        active.addView(address, spaced(12));
        status = text("", 17, TEXTO, false);
        active.addView(status, spaced(16));
        ask = column();
        ask.setBackgroundColor(0xFFF1EBFF);
        ask.setPadding(dp(16), dp(16), dp(16), dp(16));
        askText = text("", 18, TEXTO, true);
        ask.addView(askText);
        ask.addView(button("Aceptar", true, v -> decide(true)), spaced(12));
        ask.addView(button("Rechazar", false, v -> decide(false)), spaced(8));
        active.addView(ask, spaced(16));
        active.addView(button("Parar", false, v -> stopService(new Intent(this, CaptureService.class))), spaced(28));
        root.addView(active);

        error = text("", 16, 0xFFB3261E, false);
        root.addView(error, spaced(16));
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setFitsSystemWindows(true);
        s.addView(root);
        setContentView(s);
    }

    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(tick); }

    /** Solo toca el texto si cambia, para no repintar sin necesidad. */
    private static void show(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    private void update() {
        CaptureService s = CaptureService.current;
        Hub h = s == null ? null : s.hub;
        idle.setVisibility(h == null ? View.VISIBLE : View.GONE);
        active.setVisibility(h == null ? View.GONE : View.VISIBLE);
        String e = CaptureService.lastError;
        show(error, e == null ? "" : e);
        if (h == null) return;
        List<String> ips = addresses();
        StringBuilder a = new StringBuilder();
        for (String ip : ips) a.append(a.length() > 0 ? "\n" : "").append("http://").append(ip).append(':').append(CaptureService.PORT);
        show(address, ips.isEmpty() ? "Conecta el móvil a la WiFi" : a.toString());
        int n = h.viewers();
        show(status, n == 0 ? "Esperando a la tele…" : n == 1 ? "Tele conectada. Ya puedes cambiar de app."
                : n + " teles conectadas. Ya puedes cambiar de app.");
        asking = h.nextPending();
        ask.setVisibility(asking == null ? View.GONE : View.VISIBLE);
        if (asking != null) show(askText, "¿Mostrar tu pantalla en " + asking + "?");
    }

    private void decide(boolean ok) {
        CaptureService s = CaptureService.current;
        if (s != null && s.hub != null && asking != null) s.hub.decide(asking, ok);
        update();
    }

    private void askPermissions() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) p.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> missing = new ArrayList<>();
        for (String x : p) if (checkSelfPermission(x) != PackageManager.PERMISSION_GRANTED) missing.add(x);
        if (missing.isEmpty()) askScreen();
        else requestPermissions(missing.toArray(new String[0]), 1);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (code == 1 && p.length > 0) askScreen(); // sin permiso de audio se emite solo la imagen
    }

    private void askScreen() {
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : m.createScreenCaptureIntent();
        startActivityForResult(i, 2);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != 2 || result != RESULT_OK || data == null) return;
        startForegroundService(new Intent(this, CaptureService.class)
                .putExtra("code", result).putExtra("data", data).putExtra("hd", hd.isChecked()));
    }

    private void openCast() {
        for (String a : new String[]{"com.samsung.wfd.LAUNCH_WFD_PICKER_DLG", "android.settings.CAST_SETTINGS",
                "android.settings.WIFI_DISPLAY_SETTINGS"}) {
            try { startActivity(new Intent(a)); return; }
            catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        Toast.makeText(this, "Búscalo en los ajustes rápidos: Enviar pantalla o Smart View", Toast.LENGTH_LONG).show();
    }

    /** Direcciones de la red local (WiFi, cable o zona WiFi del movil), sin datos moviles ni VPN. */
    private static List<String> addresses() {
        List<String> r = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName();
                if (!n.isUp() || n.isLoopback() || !(name.startsWith("wlan") || name.startsWith("ap")
                        || name.startsWith("swlan") || name.startsWith("eth"))) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && !r.contains(a.getHostAddress())) r.add(a.getHostAddress());
            }
        } catch (SocketException | NullPointerException ignored) { }
        return r;
    }

    // ---- piezas de interfaz ----
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams spaced(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        return p;
    }

    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.2f);
        t.setPadding(0, dp(4), 0, dp(4));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s, boolean main, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setMinHeight(dp(56));
        b.setTextColor(main ? 0xFFFFFFFF : MORADO);
        b.setBackgroundTintList(ColorStateList.valueOf(main ? MORADO : 0xFFEDE6FB));
        b.setOnClickListener(l);
        return b;
    }
}
