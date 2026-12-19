package com.trasteo.rastreador;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;

import org.json.JSONArray;
import org.json.JSONObject;
import org.osmdroid.config.Configuration;
import org.osmdroid.tileprovider.tilesource.TileSourceFactory;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.MapView;
import org.osmdroid.views.overlay.Marker;
import org.osmdroid.views.overlay.Polyline;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Navegación tipo Waze: mapa con la ruta al destino, siguiente giro y voz opcional.
 * Usa la misma posición en tiempo real del celular y el mismo destino de la página web.
 */
public class NavActivity extends Activity {

    private static final int C_TEXT = 0xFF111827, C_MUTED = 0xFF6B7280, C_PRIMARY = 0xFF2563EB,
            C_OK = 0xFF16A34A, C_BAD = 0xFFDC2626, C_GRAY = 0xFF374151;
    private static final double OFF_ROUTE_M = 60, ARRIVE_M = 30, STEP_DONE_M = 25, NEAR_M = 200;
    private static final long REFETCH_MS = 15000;

    private static class Step {
        String text;
        double lat, lng, dist;
    }

    private MapView map;
    private Marker me, dst;
    private final Polyline line = new Polyline();
    private TextView instr, info, msg;
    private Button voiceBtn;
    private TextToSpeech tts;
    private boolean voice = true, ttsReady = false;
    private FusedLocationProviderClient fused;
    private LocationCallback cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private boolean hasDest = false, arrived = false, fetching = false;
    private double dLat, dLng;
    private String dLabel = "destino";
    private List<GeoPoint> routePts = new ArrayList<>();
    private List<Step> steps = new ArrayList<>();
    private int idx = 0, offCount = 0, annIdx = -1;
    private boolean annNear = false;
    private long lastFetchMs = 0;
    private Location pos;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Configuration.getInstance().setUserAgentValue("RastreadorGPS/2.0");

        FrameLayout root = new FrameLayout(this);
        map = new MapView(this);
        map.setTileSource(TileSourceFactory.MAPNIK);
        map.setMultiTouchControls(true);
        map.getController().setZoom(17.0);
        root.addView(map, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout top = panel();
        instr = text("Buscando tu posición…", 22, C_TEXT, true);
        msg = text("", 13, C_MUTED, false);
        top.addView(instr);
        top.addView(msg);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        tlp.setMargins(dp(12), dp(12), dp(12), 0);
        root.addView(top, tlp);

        LinearLayout bottom = panel();
        info = text("", 16, C_TEXT, true);
        bottom.addView(info);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button destBtn = btn("🎯 Destino", C_PRIMARY);
        destBtn.setOnClickListener(v -> elegirDestino());
        row.addView(destBtn, weight());
        voiceBtn = btn("🔊 Voz: sí", C_GRAY);
        voiceBtn.setOnClickListener(v -> {
            voice = !voice;
            voiceBtn.setText(voice ? "🔊 Voz: sí" : "🔇 Voz: no");
        });
        Button recalc = btn("↻ Recalcular", C_GRAY);
        recalc.setOnClickListener(v -> { if (pos != null) fetchRoute(pos); });
        Button salir = btn("Salir", C_BAD);
        salir.setOnClickListener(v -> finish());
        row.addView(voiceBtn, weight());
        row.addView(recalc, weight());
        row.addView(salir, weight());
        bottom.addView(row, marginTop(10));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        blp.setMargins(dp(12), 0, dp(12), dp(12));
        root.addView(bottom, blp);

        setContentView(root);

        line.setColor(0xFF2563EB);
        line.setWidth(12f);

        tts = new TextToSpeech(this, status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (ttsReady) tts.setLanguage(new Locale("es", "CO"));
        });

        cb = new LocationCallback() {
            @Override public void onLocationResult(LocationResult r) {
                if (r == null || r.getLastLocation() == null) return;
                onFix(r.getLastLocation());
            }
        };

        // Primero el destino guardado en el celular; luego se consulta la base de datos por si cambió
        applyDestJson(getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getString("dest", ""));
        loadDestination();
    }

    @Override protected void onResume() { super.onResume(); map.onResume(); startLocation(); }

    @Override protected void onPause() { super.onPause(); map.onPause(); stopLocation(); }

    @Override protected void onDestroy() {
        if (tts != null) { tts.stop(); tts.shutdown(); }
        super.onDestroy();
    }

    // ---------- Destino ----------

    /** Consulta el destino en la base de datos (la misma que usa la página web). */
    private void loadDestination() {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String db = p.getString("db", "");
        String key = p.getString("key", "");
        if (db.isEmpty() || key.isEmpty()) return;
        new Thread(() -> {
            String body = null;
            try {
                body = httpGet(db + "/track/" + URLEncoder.encode(key, "UTF-8") + "/destination.json");
            } catch (Exception ignored) { }
            final String b = body;
            ui.post(() -> {
                if (b == null) return;   // sin conexión: se usa lo guardado
                String t = b.trim();
                if (t.isEmpty() || t.equals("null")) {
                    p.edit().remove("dest").apply();
                    applyDestJson("");
                } else {
                    p.edit().putString("dest", t).apply();
                    applyDestJson(t);
                }
            });
        }).start();
    }

    /** Pone el destino en el mapa. Si cambió, la ruta anterior deja de valer. */
    private void applyDestJson(String json) {
        if (json == null || json.isEmpty()) {
            hasDest = false;
            if (dst != null) map.getOverlays().remove(dst);
            routePts = new ArrayList<>();
            steps = new ArrayList<>();
            line.setPoints(routePts);
            msg.setText("No hay destino. Toca 🎯 Destino para elegir uno.");
            instr.setText("Elige un destino");
            info.setText("");
            map.invalidate();
            return;
        }
        try {
            JSONObject j = new JSONObject(json);
            double la = j.getDouble("lat"), lo = j.getDouble("lng");
            String label = j.optString("label", "destino");
            boolean changed = !hasDest || la != dLat || lo != dLng;
            hasDest = true;
            dLat = la;
            dLng = lo;
            dLabel = label;
            if (dst == null) {
                dst = new Marker(map);
                map.getOverlays().add(dst);
            }
            dst.setPosition(new GeoPoint(dLat, dLng));
            dst.setTitle(dLabel);
            if (changed) {
                arrived = false;
                routePts = new ArrayList<>();
                steps = new ArrayList<>();
                line.setPoints(routePts);
                idx = 0;
                annIdx = -1;
                offCount = 0;
                if (pos != null) fetchRoute(pos);
                else msg.setText("Esperando tu posición…");
            }
            map.invalidate();
        } catch (Exception e) {
            msg.setText("No se pudo leer el destino guardado.");
        }
    }

    /** Elegir, cambiar o quitar el destino. Se guarda en la misma base de datos que la página web. */
    private void elegirDestino() {
        EditText in = new EditText(this);
        in.setHint("Ciudad, dirección o coordenadas (4.60, -74.08)");
        in.setSingleLine(true);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Elegir destino")
                .setView(in)
                .setPositiveButton("Guardar", (d, w) -> guardarDestino(in.getText().toString().trim()))
                .setNeutralButton("Quitar", (d, w) -> quitarDestino())
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private String destinoUrl() {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String db = p.getString("db", "");
        String key = p.getString("key", "");
        if (db.isEmpty() || key.isEmpty()) {
            toast("Primero configura la URL y la clave en la app principal");
            return null;
        }
        return db + "/track/" + enc(key) + "/destination.json";
    }

    private void guardarDestino(String q) {
        if (q.isEmpty()) { toast("Escribe una dirección o coordenadas"); return; }
        final String url = destinoUrl();
        if (url == null) return;
        msg.setText("Buscando…");
        new Thread(() -> {
            try {
                double[] c = parseCoords(q);
                String label = q;
                if (c == null) {
                    String body = httpGet("https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=es&q="
                            + enc(q));
                    if (body == null) { ui.post(() -> msg.setText("No hay conexión para buscar la dirección.")); return; }
                    JSONArray arr = new JSONArray(body);
                    if (arr.length() == 0) {
                        ui.post(() -> msg.setText("No encontré esa dirección. Prueba con más detalle o escribe coordenadas."));
                        return;
                    }
                    JSONObject r = arr.getJSONObject(0);
                    c = new double[]{r.getDouble("lat"), r.getDouble("lon")};
                    label = r.optString("display_name", q);
                }
                final String lbl = shortLabel(label);
                final String js = new JSONObject().put("lat", c[0]).put("lng", c[1]).put("label", lbl).toString();
                final int code = httpRequest("PUT", url, js);
                ui.post(() -> {
                    if (code / 100 == 2) { applyDestJson(js); msg.setText("Destino guardado: " + lbl); }
                    else msg.setText("No se pudo guardar. Revisa la conexión.");
                });
            } catch (Exception e) {
                ui.post(() -> msg.setText("No se pudo guardar el destino."));
            }
        }).start();
    }

    private void quitarDestino() {
        final String url = destinoUrl();
        if (url == null) return;
        msg.setText("Quitando destino…");
        new Thread(() -> {
            final int code = httpRequest("DELETE", url, null);
            ui.post(() -> {
                if (code / 100 == 2) {
                    getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).edit().remove("dest").apply();
                    applyDestJson("");
                } else {
                    msg.setText("No se pudo quitar. Revisa la conexión.");
                }
            });
        }).start();
    }

    /** Devuelve el código HTTP, o -1 si no hubo conexión. Solo desde un hilo de fondo. */
    private int httpRequest(String method, String url, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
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

    /** Nombre corto: "Calle 10, Medellín" en vez de la dirección completa. */
    private static String shortLabel(String s) {
        String[] parts = s.split(",");
        if (parts.length <= 2) return s.trim();
        return parts[0].trim() + ", " + parts[1].trim();
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private void toast(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show(); }

    // ---------- Posición ----------

    private void startLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            msg.setText("Falta permiso de ubicación. Ábrelo desde la app principal.");
            return;
        }
        if (fused == null) fused = LocationServices.getFusedLocationProviderClient(this);
        LocationRequest req = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3000L)
                .setMinUpdateIntervalMillis(2000L)
                .build();
        try {
            fused.requestLocationUpdates(req, cb, Looper.getMainLooper());
        } catch (SecurityException e) {
            msg.setText("Falta permiso de ubicación.");
        }
    }

    private void stopLocation() {
        if (fused != null && cb != null) fused.removeLocationUpdates(cb);
    }

    private void onFix(Location l) {
        pos = l;
        GeoPoint gp = new GeoPoint(l.getLatitude(), l.getLongitude());
        if (me == null) {
            me = new Marker(map);
            me.setTitle("Tú");
            map.getOverlays().add(me);
        }
        me.setPosition(gp);
        map.getController().setCenter(gp);

        if (!hasDest) { map.invalidate(); return; }
        if (arrived) return;
        if (dist(l.getLatitude(), l.getLongitude(), dLat, dLng) < ARRIVE_M) { arrive(); return; }

        if (routePts.isEmpty()) {
            if (!fetching && System.currentTimeMillis() - lastFetchMs > REFETCH_MS) fetchRoute(l);
            map.invalidate();
            return;
        }

        // Si te sales de la ruta, se recalcula
        if (minDistToRoute(l) > OFF_ROUTE_M) {
            offCount++;
            if (offCount >= 2 && !fetching && System.currentTimeMillis() - lastFetchMs > REFETCH_MS) {
                fetchRoute(l);
                return;
            }
        } else {
            offCount = 0;
        }

        // Pasa al siguiente giro cuando llegas al actual
        while (idx < steps.size() - 1
                && dist(l.getLatitude(), l.getLongitude(), steps.get(idx).lat, steps.get(idx).lng) < STEP_DONE_M) {
            idx++;
        }
        showStep(l);
        map.invalidate();
    }

    private void showStep(Location l) {
        Step s = steps.get(idx);
        double dNext = (idx == steps.size() - 1)
                ? dist(l.getLatitude(), l.getLongitude(), dLat, dLng)
                : dist(l.getLatitude(), l.getLongitude(), s.lat, s.lng);
        double left = dNext;
        for (int i = idx + 1; i < steps.size(); i++) left += steps.get(i).dist;

        instr.setText(s.text);
        msg.setText("En " + fmtDist(dNext));
        String eta = (l.hasSpeed() && l.getSpeed() > 1f) ? " · llegada ~" + eta(left, l.getSpeed()) : "";
        info.setText("Faltan " + fmtDist(left) + eta);

        if (idx != annIdx) { annIdx = idx; annNear = false; }
        if (!annNear && dNext < NEAR_M) {
            annNear = true;
            speak("En " + Math.round(dNext) + " metros, " + s.text);
        }
    }

    private void arrive() {
        arrived = true;
        instr.setText("¡Llegaste!");
        msg.setText(dLabel);
        info.setText("");
        speak("Llegaste a tu destino");
    }

    // ---------- Ruta ----------

    private void fetchRoute(Location l) {
        fetching = true;
        lastFetchMs = System.currentTimeMillis();
        msg.setText("Calculando ruta…");
        final String url = String.format(Locale.US,
                "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true",
                l.getLongitude(), l.getLatitude(), dLng, dLat);
        new Thread(() -> {
            List<GeoPoint> pts = null;
            List<Step> st = null;
            String err = null;
            try {
                JSONObject root = new JSONObject(httpGet(url));
                JSONObject route = root.getJSONArray("routes").getJSONObject(0);
                JSONArray coords = route.getJSONObject("geometry").getJSONArray("coordinates");
                pts = new ArrayList<>();
                for (int i = 0; i < coords.length(); i++) {
                    JSONArray c = coords.getJSONArray(i);
                    pts.add(new GeoPoint(c.getDouble(1), c.getDouble(0)));
                }
                st = new ArrayList<>();
                JSONArray arr = route.getJSONArray("legs").getJSONObject(0).getJSONArray("steps");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject so = arr.getJSONObject(i);
                    JSONObject m = so.getJSONObject("maneuver");
                    JSONArray loc = m.getJSONArray("location");
                    Step s = new Step();
                    s.lng = loc.getDouble(0);
                    s.lat = loc.getDouble(1);
                    s.dist = so.getDouble("distance");
                    s.text = instruccion(m.optString("type"), m.optString("modifier"), so.optString("name"));
                    st.add(s);
                }
            } catch (Exception e) {
                err = "No se pudo calcular la ruta. Revisa la conexión y pulsa Recalcular.";
            }
            final List<GeoPoint> fp = pts;
            final List<Step> fs = st;
            final String fe = err;
            ui.post(() -> applyRoute(fp, fs, fe));
        }).start();
    }

    private void applyRoute(List<GeoPoint> pts, List<Step> st, String err) {
        fetching = false;
        if (err != null || pts == null || pts.isEmpty() || st == null || st.isEmpty()) {
            msg.setText(err != null ? err : "No hay ruta disponible.");
            return;
        }
        routePts = pts;
        steps = st;
        idx = 0;
        annIdx = -1;
        offCount = 0;
        line.setPoints(routePts);
        if (!map.getOverlays().contains(line)) map.getOverlays().add(0, line);
        map.invalidate();
        if (pos != null) onFix(pos);
    }

    private double minDistToRoute(Location l) {
        double best = Double.MAX_VALUE;
        for (GeoPoint p : routePts) {
            double d = dist(l.getLatitude(), l.getLongitude(), p.getLatitude(), p.getLongitude());
            if (d < best) best = d;
        }
        return best;
    }

    /** Texto en español para cada maniobra de OpenStreetMap/OSRM. */
    private static String instruccion(String type, String mod, String name) {
        String lugar = (name == null || name.isEmpty()) ? "" : " por " + name;
        if ("depart".equals(type)) return "Inicia el recorrido" + lugar;
        if ("arrive".equals(type)) return "Llegas a tu destino";
        if (type != null && type.contains("roundabout") || "rotary".equals(type)) return "Toma la rotonda" + lugar;
        if ("uturn".equals(type) || "uturn".equals(mod)) return "Da la vuelta" + lugar;
        String giro;
        if ("left".equals(mod)) giro = "Gira a la izquierda";
        else if ("right".equals(mod)) giro = "Gira a la derecha";
        else if ("sharp left".equals(mod)) giro = "Gira fuerte a la izquierda";
        else if ("sharp right".equals(mod)) giro = "Gira fuerte a la derecha";
        else if ("slight left".equals(mod)) giro = "Mantente a la izquierda";
        else if ("slight right".equals(mod)) giro = "Mantente a la derecha";
        else if ("straight".equals(mod)) giro = "Sigue recto";
        else giro = "Continúa";
        return giro + lugar;
    }

    // ---------- Utilidades ----------

    private void speak(String texto) {
        if (voice && ttsReady && tts != null) tts.speak(texto, TextToSpeech.QUEUE_FLUSH, null, "nav");
    }

    private String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "RastreadorGPS/2.0");
            if (c.getResponseCode() != 200) return null;
            try (InputStream is = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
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

    private static double dist(double la1, double lo1, double la2, double lo2) {
        float[] r = new float[1];
        Location.distanceBetween(la1, lo1, la2, lo2, r);
        return r[0];
    }

    private static String fmtDist(double m) {
        return m < 1000 ? Math.round(m) + " m" : String.format(Locale.US, "%.1f km", m / 1000.0);
    }

    private static String eta(double metros, float velocidadMs) {
        long mins = Math.round(metros / velocidadMs / 60.0);
        return new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date(System.currentTimeMillis() + mins * 60000L));
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    private LinearLayout panel() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        l.setBackgroundColor(0xF2FFFFFF);
        return l;
    }

    private Button btn(String s, int color) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(color);
        return b;
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private LinearLayout.LayoutParams marginTop(int d) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(d), 0, 0);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
