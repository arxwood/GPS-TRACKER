package com.trasteo.rastreador;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    static final String PREFS = "config";
    private static final int REQ_PERMS = 10;

    private EditText urlInput, keyInput, intervalInput;
    private TextView status;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshStatus();
            ui.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        root.addView(label("URL de Firebase Realtime Database"));
        urlInput = new EditText(this);
        urlInput.setHint("https://mi-proyecto-default-rtdb.firebaseio.com");
        urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setText(p.getString("db", ""));
        root.addView(urlInput);

        root.addView(label("Clave secreta (la misma que en la app web)"));
        keyInput = new EditText(this);
        keyInput.setText(p.getString("key", ""));
        root.addView(keyInput);

        Button gen = new Button(this);
        gen.setText("Generar clave nueva");
        gen.setOnClickListener(v -> keyInput.setText(randomKey()));
        root.addView(gen);

        root.addView(label("Enviar ubicación cada (segundos)"));
        intervalInput = new EditText(this);
        intervalInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        intervalInput.setText(String.valueOf(p.getInt("interval", 30)));
        root.addView(intervalInput);

        Button start = new Button(this);
        start.setText("▶ Iniciar rastreo");
        start.setOnClickListener(v -> onStartClicked());
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("■ Detener rastreo");
        stop.setOnClickListener(v -> stopTracking());
        root.addView(stop);

        status = new TextView(this);
        status.setPadding(0, dp(16), 0, 0);
        status.setTextSize(16);
        root.addView(status);

        TextView hint = new TextView(this);
        hint.setPadding(0, dp(16), 0, 0);
        hint.setText("El rastreo sigue funcionando con la pantalla apagada y la app cerrada. "
                + "Verás una notificación fija mientras esté activo. Si no hay señal, "
                + "las ubicaciones se guardan y se envían cuando vuelva internet.");
        root.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    @Override protected void onResume() { super.onResume(); ui.post(refresher); }
    @Override protected void onPause() { super.onPause(); ui.removeCallbacks(refresher); }

    private void onStartClicked() {
        String db = urlInput.getText().toString().trim().replaceAll("/+$", "");
        String key = keyInput.getText().toString().trim();
        int interval;
        try { interval = Integer.parseInt(intervalInput.getText().toString().trim()); }
        catch (NumberFormatException e) { interval = 30; }
        if (interval < 5) interval = 5;

        if (!db.startsWith("https://")) { toast("La URL debe empezar con https://"); return; }
        if (key.length() < 16) { toast("La clave debe tener al menos 16 caracteres"); return; }

        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("db", db).putString("key", key).putInt("interval", interval).apply();

        List<String> needed = new ArrayList<>();
        needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS);

        List<String> missing = new ArrayList<>();
        for (String perm : needed) {
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm);
        }
        if (missing.isEmpty()) startTracking();
        else requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMS) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            startTracking();
        } else {
            toast("Sin permiso de ubicación precisa no se puede rastrear");
        }
    }

    private void startTracking() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) { }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("running", true).apply();
        startForegroundService(new Intent(this, TrackingService.class));
        toast("Rastreo iniciado");
    }

    private void stopTracking() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("running", false).apply();
        stopService(new Intent(this, TrackingService.class));
        toast("Rastreo detenido");
    }

    private void refreshStatus() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean running = p.getBoolean("running", false);
        status.setText((running ? "🟢 ACTIVO\n" : "⚪ Detenido\n") + p.getString("status", ""));
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, 0);
        return t;
    }

    private String randomKey() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
