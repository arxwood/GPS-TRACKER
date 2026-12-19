package com.trasteo.rastreador;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servicio en primer plano: pide la ubicación al proveedor Fused (GPS + red) cada pocos
 * segundos y la envía aunque la pantalla esté apagada o la app cerrada. Los puntos sin
 * enviar se guardan en un archivo, así no se pierden si el celular se queda sin señal.
 */
public class TrackingService extends Service {

    private static final String CHANNEL = "rastreo";
    private static final int NOTIF_ID = 1;
    private static final int MAX_PENDING = 20000;
    private static final int BATCH = 200;
    // Acción de las ubicaciones que entrega el proveedor (PendingIntent): despierta el servicio aunque la app esté en segundo plano
    private static final String ACTION_LOCATION = "com.trasteo.rastreador.LOCATION";
    private static final String PUSH_CHARS ="-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz";

    // Precisión mínima para mostrar la posición actual; por encima de MAX_ACC_HISTORY_M se descarta.
    private static final float MAX_ACC_LIVE_M = 50f;
    private static final float MAX_ACC_HISTORY_M = 50f;
    // Cada cuánto se reintenta enviar lo que quedó pendiente (sin señal)
    private static final long RETRY_MS = 10000;
    // Si en este tiempo no hay una posición precisa, se acepta una de hasta MAX_ACC_FALLBACK_M
    private static final float MAX_ACC_FALLBACK_M = 150f;
    private static final long STALE_LIVE_MS = 60000;
    // Si no llega ninguna ubicación en este tiempo, se vuelven a pedir las actualizaciones
    private static final long WATCHDOG_MS = 60000;
    // Cada cuánto se consulta el destino guardado desde la página web
    private static final long DEST_MS = 30000;

    private FusedLocationProviderClient fused;
    private PendingIntent locationPi;
    private LocationRequest req;
    private long intervalMs = 10000;
    private String db, key, deviceId, deviceName;
    private boolean started = false;
    private int sentCount = 0;
    private JSONObject lastPoint;   // último punto creado (solo hilo principal)
    private long lastFixMs = 0;     // última ubicación recibida de cualquier precisión (hilo principal)
    private long lastLiveMs = 0;    // última vez que se actualizó la posición actual (hilo principal)
    private long lastRestartMs = 0; // última vez que el vigilante reinició las actualizaciones
    private Location lastLoc;       // última ubicación razonablemente precisa (hilo principal)
    private long lastDestMs = 0;    // última consulta del destino

    private final SecureRandom rnd = new SecureRandom();
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    // Solo se usan desde el hilo "net"
    private final List<String[]> pending = new ArrayList<>(); // {id, json}
    private File pendingFile;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;

    // Reintenta enviar lo pendiente. No reenvía ninguna ubicación vieja como si fuera nueva.
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            final JSONObject p = lastPoint;
            if (p != null) net.execute(() -> { if (!pending.isEmpty()) flush(p, false); });
            long now = System.currentTimeMillis();
            if (now - lastFixMs > WATCHDOG_MS && req != null && now - lastRestartMs > WATCHDOG_MS) {
                // El proveedor dejó de entregar ubicaciones: se vuelven a pedir
                lastRestartMs = now;
                try {
                    fused.removeLocationUpdates(locationPi);
                    fused.requestLocationUpdates(req, locationPi);
                } catch (Exception ignored) { }
            }
            if (now - lastFixMs > 20000) {
                showWaiting("Sin ubicación nueva desde hace " + (now - lastFixMs) / 1000 + " s. "
                        + "Revisa que el GPS esté activo.");
            }
            if (now - lastDestMs > DEST_MS) {
                lastDestMs = now;
                net.execute(TrackingService.this::fetchDestination);
            }
            if (lastLoc != null) updateGuide(lastLoc);
            handler.postDelayed(this, RETRY_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (!p.getBoolean("running", false)) { stopSelf(); return START_NOT_STICKY; }
        if (started) { handleLocationIntent(intent); return START_STICKY; }

        db = p.getString("db", "");
        key = p.getString("key", "");
        deviceName = p.getString("name", Build.MODEL);
        deviceId = p.getString("deviceId", MainActivity.slug(deviceName));
        intervalMs = p.getInt("interval", 10) * 1000L;
        if (db.isEmpty() || key.isEmpty()) { stopSelf(); return START_NOT_STICKY; }

        createChannel();
        try {
            Notification n = buildNotification("Esperando señal GPS…");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            saveStatus("No se pudo iniciar el servicio. Abre la app y pulsa Iniciar.");
            stopSelf();
            return START_NOT_STICKY;
        }

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rastreador:gps");
            wakeLock.acquire(48 * 60 * 60 * 1000L);
        }

        pendingFile = new File(getFilesDir(), "pendientes.txt");
        net.execute(this::loadPending);

        locationPi = buildLocationPi();
        req = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(Math.min(5000L, intervalMs))
                .setWaitForAccurateLocation(false)
                .build();
        fused = LocationServices.getFusedLocationProviderClient(this);
        try {
            fused.requestLocationUpdates(req, locationPi);
        } catch (SecurityException e) {
            saveStatus("Falta permiso de ubicación. Abre la app y pulsa Iniciar.");
        }

        lastFixMs = System.currentTimeMillis();
        handler.postDelayed(tick, RETRY_MS);
        started = true;
        saveStatus("Esperando señal GPS…");
        handleLocationIntent(intent);
        return START_STICKY;
    }

    /** PendingIntent que recibe las ubicaciones del proveedor, aunque el proceso esté en segundo plano. */
    private PendingIntent buildLocationPi() {
        Intent i = new Intent(this, TrackingService.class).setAction(ACTION_LOCATION);
        return PendingIntent.getService(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
    }

    /** Procesa las ubicaciones que llegan en un intent del proveedor. */
    private void handleLocationIntent(Intent intent) {
        if (intent == null || !ACTION_LOCATION.equals(intent.getAction())) return;
        LocationResult r = LocationResult.extractResult(intent);
        if (r == null) return;
        for (Location l : r.getLocations()) handleFix(l);
    }

    /**
     * Filtra por precisión: la posición actual se actualiza con fijaciones precisas, o con una
     * menos precisa si hace rato que no hay ninguna. Nada se descarta sin avisar en el estado.
     */
    private void handleFix(Location l) {
        long now = System.currentTimeMillis();
        lastFixMs = now;
        float acc = l.hasAccuracy() ? l.getAccuracy() : Float.MAX_VALUE;
        if (acc <= MAX_ACC_FALLBACK_M) lastLoc = l;
        if (acc <= MAX_ACC_LIVE_M) {
            send(l, true);
        } else if (acc <= MAX_ACC_FALLBACK_M && now - lastLiveMs > STALE_LIVE_MS) {
            send(l, true);
        } else if (acc <= MAX_ACC_HISTORY_M) {
            send(l, false);
        } else {
            showWaiting("Señal GPS débil (±" + Math.round(acc) + " m). Esperando una posición más precisa.");
        }
    }

    // ---------- Guía hasta el destino ----------

    /** Descarga el destino que se marcó en la página web (o lo borra si ya no hay). Hilo "net". */
    private void fetchDestination() {
        try {
            String body = httpGet(db + "/track/" + URLEncoder.encode(key, "UTF-8") + "/destination.json");
            if (body == null) return;   // sin conexión: se conserva el último destino
            SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
            String t = body.trim();
            if (t.isEmpty() || t.equals("null")) p.edit().remove("dest").apply();
            else p.edit().putString("dest", t).apply();
        } catch (Exception ignored) { }
    }

    private String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            if (c.getResponseCode() != 200) return null;
            try (InputStream is = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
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

    /** Calcula distancia, dirección y hora estimada hasta el destino, y lo guarda para la pantalla. */
    private void updateGuide(Location l) {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String d = p.getString("dest", "");
        String texto;
        if (d.isEmpty()) {
            texto = "No hay destino. Márcalo en la página web para ver cuánto falta.";
        } else {
            try {
                JSONObject j = new JSONObject(d);
                Location dl = new Location("destino");
                dl.setLatitude(j.getDouble("lat"));
                dl.setLongitude(j.getDouble("lng"));
                float dist = l.distanceTo(dl);
                StringBuilder sb = new StringBuilder("Destino: " + j.optString("label", "sin nombre") + "\n");
                if (dist < 30) {
                    sb.append("¡Llegaste!");
                } else {
                    sb.append("Faltan ").append(dist < 1000
                            ? Math.round(dist) + " m"
                            : String.format(Locale.US, "%.1f km", dist / 1000f)).append("\n");
                    sb.append("Dirección: ").append(compass(l.bearingTo(dl))).append("\n");
                    if (l.hasSpeed() && l.getSpeed() > 1f) {
                        long mins = Math.round(dist / l.getSpeed() / 60f);
                        String hora = new SimpleDateFormat("HH:mm", Locale.getDefault())
                                .format(new Date(System.currentTimeMillis() + mins * 60000L));
                        sb.append("Llegada aprox.: ").append(hora).append(" (").append(mins).append(" min)");
                    } else {
                        sb.append("Llegada: no se estima porque estás quieto.");
                    }
                }
                texto = sb.toString();
            } catch (Exception e) {
                texto = "No se pudo leer el destino guardado.";
            }
        }
        p.edit().putString("guide", texto).apply();
    }

    private static String compass(float grados) {
        String[] n = {"Norte", "Noreste", "Este", "Sureste", "Sur", "Suroeste", "Oeste", "Noroeste"};
        float a = ((grados % 360) + 360) % 360;
        return n[(int) (Math.round(a / 45.0) % 8)];
    }

    /** Muestra en la app el motivo de la espera, sin tocar lo que ya se envió. */
    private void showWaiting(String motivo) {
        long secs = (System.currentTimeMillis() - lastFixMs) / 1000;
        saveStatus(motivo + "\nDispositivo: " + deviceName
                + "\nÚltima ubicación recibida hace " + secs + " s · Enviados: " + sentCount);
        updateNotification("Sin ubicación nueva hace " + secs + " s");
    }

    /**
     * @param live true: también actualiza la posición actual (last). false: solo historial.
     */
    private void send(Location l, boolean live) {
        long now = System.currentTimeMillis();
        final JSONObject point = new JSONObject();
        try {
            point.put("lat", l.getLatitude());
            point.put("lng", l.getLongitude());
            point.put("acc", Math.round(l.getAccuracy()));
            if (l.hasSpeed()) point.put("spd", l.getSpeed());
            // Hora de la medición (no la del envío): una ubicación guardada sin señal conserva su hora real
            point.put("t", l.getTime() > 0 ? l.getTime() : now);
            point.put("src", l.getProvider());
            point.put("int", intervalMs / 1000);
            point.put("name", deviceName);
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) point.put("bat", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        } catch (Exception ignored) { }
        lastPoint = point;
        if (live) lastLiveMs = now;

        final String id = pushId(now);
        final boolean updateLast = live;
        net.execute(() -> {
            String[] item = {id, point.toString()};
            pending.add(item);
            appendPending(item);
            if (pending.size() > MAX_PENDING) {
                while (pending.size() > MAX_PENDING) pending.remove(0);
                rewritePending();
            }
            flush(point, updateLast);
        });
    }

    /** Envía lo pendiente en lotes, del más antiguo al más nuevo. */
    private void flush(JSONObject point, boolean updateLast) {
        String base;
        try {
            base = db + "/track/" + URLEncoder.encode(key, "UTF-8") + "/devices/" + URLEncoder.encode(deviceId, "UTF-8");
        } catch (Exception e) { return; }

        boolean removed = false;
        while (!pending.isEmpty()) {
            int n = Math.min(BATCH, pending.size());
            JSONObject batch = new JSONObject();
            try {
                for (int i = 0; i < n; i++) batch.put(pending.get(i)[0], new JSONObject(pending.get(i)[1]));
            } catch (Exception e) { pending.subList(0, n).clear(); removed = true; continue; }
            if (!http("PATCH", base + "/history.json", batch.toString())) break;
            pending.subList(0, n).clear();
            sentCount += n;
            removed = true;
        }
        if (removed) rewritePending();

        boolean ok = pending.isEmpty();
        if (ok && updateLast) ok = http("PUT", base + "/last.json", point.toString());

        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        saveStatus((ok ? "Último envío: " + time : "Sin internet, guardando y reintentando (" + time + ")")
                + "\nDispositivo: " + deviceName
                + "\nEnviados: " + sentCount + " · Pendientes: " + pending.size()
                + "\nPrecisión: ±" + point.optInt("acc") + " m · Batería: " + point.optInt("bat", -1) + "%");
        final int pend = pending.size();
        final boolean done = ok;   // copia final: ok se reasigna arriba
        handler.post(() -> updateNotification(done
                ? "Enviado " + time + " · ±" + point.optInt("acc") + " m"
                : "Sin internet · " + pend + " ubicaciones guardadas"));
    }

    // ---------- Pendientes en disco ----------

    private void loadPending() {
        pending.clear();
        if (!pendingFile.exists()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(pendingFile))) {
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab > 0) pending.add(new String[]{line.substring(0, tab), line.substring(tab + 1)});
            }
        } catch (Exception ignored) { }
        saveStatus("Recuperadas " + pending.size() + " ubicaciones guardadas sin enviar");
    }

    private void appendPending(String[] item) {
        try (FileOutputStream os = new FileOutputStream(pendingFile, true)) {
            os.write((item[0] + "\t" + item[1] + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private void rewritePending() {
        if (pending.isEmpty()) { pendingFile.delete(); return; }
        File tmp = new File(getFilesDir(), "pendientes.tmp");
        try (FileOutputStream os = new FileOutputStream(tmp)) {
            StringBuilder sb = new StringBuilder();
            for (String[] it : pending) sb.append(it[0]).append('\t').append(it[1]).append('\n');
            os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { return; }
        tmp.renameTo(pendingFile);
    }

    /** Clave ordenada por tiempo (mismo formato que Firebase), así el historial queda en orden. */
    private String pushId(long t) {
        char[] c = new char[20];
        for (int i = 7; i >= 0; i--) { c[i] = PUSH_CHARS.charAt((int) (t % 64)); t /= 64; }
        for (int i = 8; i < 20; i++) c[i] = PUSH_CHARS.charAt(rnd.nextInt(64));
        return new String(c);
    }

    // ---------- Red ----------

    private boolean http(String method, String url, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            if ("PATCH".equals(method)) {
                // HttpURLConnection no admite PATCH: Firebase acepta este encabezado
                c.setRequestMethod("POST");
                c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else {
                c.setRequestMethod(method);
            }
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream is = code < 400 ? c.getInputStream() : c.getErrorStream();
            if (is != null) is.close();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- Notificación y estado ----------

    private void saveStatus(String s) {
        getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).edit().putString("status", s).apply();
    }

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Rastreo GPS", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Rastreando: " + (deviceName == null ? "" : deviceName))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && started) nm.notify(NOTIF_ID, buildNotification(text));
    }

    @Override
    public void onDestroy() {
        started = false;
        handler.removeCallbacks(tick);
        if (fused != null && locationPi != null) {
            try { fused.removeLocationUpdates(locationPi); } catch (Exception ignored) { }
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        net.shutdown(); // los pendientes quedan guardados en disco
        saveStatus("Detenido");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
