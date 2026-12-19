package com.trasteo.rastreador;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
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

    // Colores de la interfaz
    private static final int C_BG = 0xFFF3F4F6, C_TEXT = 0xFF111827, C_MUTED = 0xFF6B7280;
    private static final int C_PRIMARY = 0xFF2563EB, C_OK = 0xFF16A34A, C_BAD = 0xFFDC2626, C_LINE = 0xFFD1D5DB;

    private EditText urlInput, keyInput, nameInput, intervalInput;
    private LinearLayout configCard, statusCard;
    private View statusDot;
    private TextView statusTitle, statusDetail, statusWarn;
    private Button stopBtn;
    private TextView guideText, destMsg;
    private EditText destInput;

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
        root.setPadding(dp(16), dp(20), dp(16), dp(24));

        // Encabezado
        root.addView(text("Rastreador GPS", 24, C_TEXT, true));
        root.addView(text("Ubicación en tiempo casi real", 14, C_MUTED, false));

        // Estado (siempre visible)
        statusCard = card();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(android.view.Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dotLp.setMargins(0, 0, dp(10), 0);
        top.addView(statusDot, dotLp);
        statusTitle = text("", 18, C_TEXT, true);
        top.addView(statusTitle);
        statusCard.addView(top);
        statusDetail = text("", 14, C_MUTED, false);
        statusDetail.setPadding(0, dp(8), 0, 0);
        statusCard.addView(statusDetail);
        statusWarn = text("", 13, C_BAD, false);
        statusWarn.setPadding(0, dp(8), 0, 0);
        statusCard.addView(statusWarn);
        stopBtn = button("■ Detener rastreo", C_BAD);
        stopBtn.setOnClickListener(v -> stopTracking());
        statusCard.addView(stopBtn, marginTop(14));
        root.addView(statusCard, marginTop(16));

        // Configuración (se oculta mientras el rastreo está activo)
        configCard = card();
        configCard.addView(text("Configuración", 16, C_TEXT, true));

        configCard.addView(label("URL de Firebase Realtime Database"));
        urlInput = field(InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setHint("https://mi-proyecto-default-rtdb.firebaseio.com");
        urlInput.setText(p.getString("db", ""));
        configCard.addView(urlInput);

        configCard.addView(label("Clave secreta (la misma en todos tus dispositivos)"));
        keyInput = field(InputType.TYPE_CLASS_TEXT);
        keyInput.setText(p.getString("key", ""));
        configCard.addView(keyInput);
        Button gen = button("Generar clave nueva", 0xFF374151);
        gen.setOnClickListener(v -> keyInput.setText(randomKey()));
        configCard.addView(gen, marginTop(8));

        configCard.addView(label("Nombre de este dispositivo"));
        nameInput = field(InputType.TYPE_CLASS_TEXT);
        nameInput.setHint("Ej: Celular Ana");
        nameInput.setText(p.getString("name", Build.MODEL));
        configCard.addView(nameInput);

        configCard.addView(label("Enviar ubicación cada (segundos, recomendado 10 a 15)"));
        intervalInput = field(InputType.TYPE_CLASS_NUMBER);
        intervalInput.setText(String.valueOf(p.getInt("interval", 10)));
        configCard.addView(intervalInput);

        Button start = button("▶ Iniciar rastreo", C_OK);
        start.setOnClickListener(v -> onStartClicked());
        configCard.addView(start, marginTop(16));
        root.addView(configCard, marginTop(14));

        // Guía hasta un destino: distancia, dirección y hora estimada (lo calcula el servicio)
        LinearLayout guide = card();
        guide.addView(text("🧭 Guía hasta un destino", 16, C_TEXT, true));
        guideText = text("Cargando destino…", 14, C_MUTED, false);
        guide.addView(guideText);

        // Marcar o quitar el destino desde la app (se guarda igual que en la página web)
        destInput = field(InputType.TYPE_CLASS_TEXT);
        destInput.setHint("Ciudad, dirección o coordenadas (4.60, -74.08)");
        guide.addView(destInput, marginTop(12));
        LinearLayout destRow = new LinearLayout(this);
        destRow.setOrientation(LinearLayout.HORIZONTAL);
        Button saveDest = button("Guardar destino", C_PRIMARY);
        saveDest.setOnClickListener(v -> setDestination(false));
        Button clearDest = button("Quitar", C_BAD);
        clearDest.setOnClickListener(v -> setDestination(true));
        destRow.addView(saveDest, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        destRow.addView(clearDest, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        guide.addView(destRow, marginTop(8));
        destMsg = text("", 13, C_MUTED, false);
        guide.addView(destMsg, marginTop(6));
        Button nav = button("🧭 Abrir navegación", C_OK);
        nav.setOnClickListener(v -> startActivity(new Intent(this, NavActivity.class)));
        guide.addView(nav, marginTop(10));
        root.addView(guide, marginTop(14));

        // Consejos
        LinearLayout tips = card();
        tips.addView(text("Consejos", 16, C_TEXT, true));
        tips.addView(text("• Funciona con la pantalla apagada y la app cerrada (verás una notificación fija).\n"
                + "• Sin señal, las ubicaciones se guardan en el celular y se envían al volver internet.\n"
                + "• Si el celular se reinicia, el rastreo vuelve a arrancar solo. Para eso, en el permiso "
                + "de ubicación elige \"Permitir todo el tiempo\".\n"
                + "• En Ajustes → Apps → Rastreador GPS → Batería, elige \"Sin restricciones\".", 14, C_MUTED, false));
        root.addView(tips, marginTop(14));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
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
        refreshStatus();
    }

    private void stopTracking() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("running", false).apply();
        stopService(new Intent(this, TrackingService.class));
        toast("Rastreo detenido");
        refreshStatus();
    }

    /** Con el rastreo activo se oculta la configuración; solo se ve el estado. */
    private void refreshStatus() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean running = p.getBoolean("running", false);

        configCard.setVisibility(running ? View.GONE : View.VISIBLE);
        stopBtn.setVisibility(running ? View.VISIBLE : View.GONE);

        statusTitle.setText(running ? "Activo" : "Detenido");
        statusTitle.setTextColor(running ? C_OK : C_MUTED);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(running ? C_OK : C_MUTED);
        statusDot.setBackground(dot);

        statusDetail.setText(running
                ? p.getString("status", "Esperando señal GPS…")
                : "Configura la URL y la clave, y pulsa Iniciar rastreo.");
        guideText.setText(running
                ? p.getString("guide", "Esperando la primera ubicación para calcular la guía.")
                : "Inicia el rastreo para ver la guía. El destino se marca en la página web.");

        boolean bgMissing = Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED;
        statusWarn.setText(running && bgMissing
                ? "⚠️ Ubicación no está en \"Permitir todo el tiempo\": si el celular se reinicia, "
                  + "tendrás que abrir la app y pulsar Iniciar."
                : "");
        statusWarn.setVisibility(statusWarn.getText().length() == 0 ? View.GONE : View.VISIBLE);
    }

    static String slug(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        if (n.length() > 40) n = n.substring(0, 40);
        return n.isEmpty() ? "dispositivo" : n;
    }

    // ---------- Estilos ----------

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView label(String s) {
        TextView t = text(s, 13, C_MUTED, true);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    private EditText field(int inputType) {
        EditText e = new EditText(this);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTextSize(16);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFFFFFFFF);
        g.setCornerRadius(dp(10));
        g.setStroke(dp(1), C_LINE);
        e.setBackground(g);
        return e;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.WHITE);
        g.setCornerRadius(dp(16));
        c.setBackground(g);
        c.setElevation(dp(2));
        return c;
    }

    private Button button(String s, int color) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(12));
        b.setBackground(g);
        b.setMinHeight(dp(50));
        return b;
    }

    private LinearLayout.LayoutParams marginTop(int d) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(d), 0, 0);
        return lp;
    }

    private String randomKey() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---------- Destino desde la app ----------

    /** Guarda o quita el destino en la base de datos (la misma que lee la página web). */
    private void setDestination(boolean remove) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        String db = p.getString("db", "");
        String key = p.getString("key", "");
        if (db.isEmpty() || key.isEmpty()) { toast("Primero configura la URL y la clave"); return; }
        final String url = db + "/track/" + enc(key) + "/destination.json";

        if (remove) {
            destMsg.setText("Quitando destino…");
            new Thread(() -> {
                int code = httpRequest("DELETE", url, null);
                ui.post(() -> destMsg.setText(code / 100 == 2
                        ? "Destino quitado. También desaparece en la página."
                        : "No se pudo quitar. Revisa la conexión."));
            }).start();
            return;
        }

        final String q = destInput.getText().toString().trim();
        if (q.isEmpty()) { toast("Escribe una dirección o coordenadas"); return; }
        destMsg.setText("Buscando…");
        new Thread(() -> {
            String msg;
            try {
                double[] c = parseCoords(q);
                String label = q;
                if (c == null) {
                    String body = httpGet("https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=es&q="
                            + enc(q));
                    if (body == null) { ui.post(() -> destMsg.setText("No hay conexión para buscar la dirección.")); return; }
                    org.json.JSONArray arr = new org.json.JSONArray(body);
                    if (arr.length() == 0) {
                        ui.post(() -> destMsg.setText("No encontré esa dirección. Prueba con más detalle o escribe coordenadas."));
                        return;
                    }
                    org.json.JSONObject r = arr.getJSONObject(0);
                    c = new double[]{r.getDouble("lat"), r.getDouble("lon")};
                    label = r.optString("display_name", q);
                }
                org.json.JSONObject d = new org.json.JSONObject()
                        .put("lat", c[0]).put("lng", c[1]).put("label", shortLabel(label));
                int code = httpRequest("PUT", url, d.toString());
                msg = code / 100 == 2
                        ? "Destino guardado: " + shortLabel(label) + ". Se verá en la página y en la guía."
                        : "No se pudo guardar. Revisa la conexión.";
            } catch (Exception e) {
                msg = "No se pudo guardar el destino.";
            }
            final String m = msg;
            ui.post(() -> destMsg.setText(m));
        }).start();
    }

    private static String enc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    /** Devuelve el código HTTP, o -1 si no hubo conexión. Solo se llama desde un hilo de fondo. */
    private int httpRequest(String method, String url, String body) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (java.io.OutputStream os = c.getOutputStream()) { os.write(body.getBytes("UTF-8")); }
            }
            return c.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Devuelve el texto de la respuesta, o null si falla. Solo desde un hilo de fondo. */
    private String httpGet(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "RastreadorGPS/2.0");
            if (c.getResponseCode() != 200) return null;
            try (java.io.InputStream is = c.getInputStream()) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = is.read(buf)) != -1) bo.write(buf, 0, n);
                return bo.toString("UTF-8");
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Si el texto son coordenadas ("4.60, -74.08"), las devuelve; si no, null. */
    private static double[] parseCoords(String q) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^\\s*(-?\\d{1,2}(?:\\.\\d+)?)\\s*[, ]\\s*(-?\\d{1,3}(?:\\.\\d+)?)\\s*$").matcher(q);
        if (!m.matches()) return null;
        double lat = Double.parseDouble(m.group(1));
        double lng = Double.parseDouble(m.group(2));
        if (Math.abs(lat) > 90 || Math.abs(lng) > 180) return null;
        return new double[]{lat, lng};
    }

    /** Nombre corto para mostrar: "Calle 10, Medellín" en vez de la dirección completa. */
    private static String shortLabel(String s) {
        String[] parts = s.split(",");
        if (parts.length <= 2) return s.trim();
        return parts[0].trim() + ", " + parts[1].trim();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
