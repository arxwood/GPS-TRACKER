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
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    static final String PREFS = "config";
    private static final int REQ_PERMS = 10;
    private static final int REQ_BG = 11;

    private EditText urlInput, keyInput, nameInput, intervalInput;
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

        root.addView(label("Clave secreta (la misma en todos tus dispositivos)"));
        keyInput = new EditText(this);
        keyInput.setText(p.getString("key", ""));
        root.addView(keyInput);

        Button gen = new Button(this);
        gen.setText("Generar clave nueva");
        gen.setOnClickListener(v -> keyInput.setText(randomKey()));
        root.addView(gen);

        root.addView(label("Nombre de este dispositivo (distinto en cada celular)"));
        nameInput = new EditText(this);
        nameInput.setHint("Ej: Celular Ana");
        nameInput.setText(p.getString("name", Build.MODEL));
        root.addView(nameInput);

        root.addView(label("Enviar ubicación cada (segundos, recomendado 10 a 15)"));
        intervalInput = new EditText(this);
        intervalInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        intervalInput.setText(String.valueOf(p.getInt("interval", 10)));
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
        hint.setText("• Funciona con la pantalla apagada y la app cerrada (verás una notificación fija).\n"
                + "• Sin señal, las ubicaciones se guardan en el celular y se envían al volver internet, "
                + "aunque el celular se apague o reinicie.\n"
                + "• Si el celular se reinicia, el rastreo vuelve a arrancar solo. Para eso, en el permiso "
                + "de ubicación elige \"Permitir todo el tiempo\".");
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
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) name = Build.MODEL;
        int interval;
        try { interval = Integer.parseInt(intervalInput.getText().toString().trim()); }
        catch (NumberFormatException e) { interval = 10; }
        if (interval < 5) interval = 5;

        if (!db.startsWith("https://")) { toast("La URL debe empezar con https://"); return; }
        if (key.length() < 16) { toast("La clave debe tener al menos 16 caracteres"); return; }

        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("db", db).putString("key", key)
                .putString("name", name).putString("deviceId", slug(name))
                .putInt("interval", interval).apply();

        List<String> needed = new ArrayList<>();
        needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS);

        List<String> missing = new ArrayList<>();
        for (String perm : needed) {
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm);
        }
        if (missing.isEmpty()) askBackgroundThenStart();
        else requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
    }

    /** "Permitir todo el tiempo" hace falta para que el rastreo arranque solo tras un reinicio. */
    private void askBackgroundThenStart() {
        if (Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
                && !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("bgAsked", false)) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("bgAsked", true).apply();
            toast("Elige \"Permitir todo el tiempo\" para que el rastreo se reinicie solo");
            requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG);
            return;
        }
        startTracking();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_BG) { startTracking(); return; }
        if (requestCode != REQ_PERMS) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            askBackgroundThenStart();
        } else {
            toast("Sin permiso de ubicación precisa no se puede rastrear");
        }
    }

    private void startTracking() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("running", true).apply();
        // Si ya corría, se detiene y vuelve a iniciar para tomar la configuración nueva
        stopService(new Intent(this, TrackingService.class));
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
        String bg = "";
        if (Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            bg = "\n⚠️ Ubicación no está en \"Permitir todo el tiempo\": si el celular se reinicia, "
                    + "tendrás que abrir la app y pulsar Iniciar.";
        }
        status.setText((running ? "🟢 ACTIVO\n" : "⚪ Detenido\n") + p.getString("status", "") + bg);
    }

    static String slug(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        if (n.length() > 40) n = n.substring(0, 40);
        return n.isEmpty() ? "dispositivo" : n;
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
