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
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

import java.io.BufferedReader;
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
 * Servicio en primer plano: lee el GPS y envía coordenadas aunque la pantalla
 * esté apagada o la app cerrada. Los puntos sin enviar se guardan en un archivo,
 * así no se pierden si el celular se queda sin señal y luego se apaga.
 */
public class TrackingService extends Service implements LocationListener {

    private static final String CHANNEL = "rastreo";
    private static final int NOTIF_ID = 1;
    private static final int MAX_PENDING = 20000;
    private static final int BATCH = 200;
    private static final String PUSH_CHARS = "-0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz";

    private LocationManager lm;
    private Location last;
    private long lastGpsFix = 0;
    private long lastSent = 0;
    private long lastFixAt = 0;      // cuándo llegó la última ubicación nueva
    private long lastSentFixAt = 0;  // la ubicación nueva que ya se envió
    private long intervalMs = 30000;
    private String db, key, deviceId, deviceName;
    private boolean started = false;
    private int sentCount = 0;

    private final SecureRandom rnd = new SecureRandom();
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    // Solo se usan desde el hilo "net"
    private final List<String[]> pending = new ArrayList<>(); // {id, json}
    private File pendingFile;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;

    // Reintenta lo pendiente y envía una ubicación nueva que quedó sin enviar.
    // NO reenvía una ubicación vieja: si el GPS no da datos, la web debe mostrar "sin señal".
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (last != null && lastFixAt > lastSentFixAt
                    && System.currentTimeMillis() - lastSent >= intervalMs) send(last);
            handler.postDelayed(this, 5000);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (!p.getBoolean("running", false)) { stopSelf(); return START_NOT_STICKY; }
        if (started) return START_STICKY;

        db = p.getString("db", "");
        key = p.getString("key", "");
        deviceName = p.getString("name", Build.MODEL);
        deviceId = p.getString("deviceId", MainActivity.slug(deviceName));
        intervalMs = p.getInt("interval", 30) * 1000L;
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

        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            long minTime = Math.min(intervalMs, 10000);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTime, 0, this, Looper.getMainLooper());
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, minTime, 0, this, Looper.getMainLooper());
            }
        } catch (SecurityException | IllegalArgumentException e) {
            saveStatus("Falta permiso de ubicación o el GPS está apagado");
        }

        handler.postDelayed(tick, 5000);
        started = true;
        saveStatus("Esperando señal GPS…");
        return START_STICKY;
    }

    @Override
    public void onLocationChanged(Location l) {
        long now = System.currentTimeMillis();
        if (LocationManager.GPS_PROVIDER.equals(l.getProvider())) {
            lastGpsFix = now;
        } else if (now - lastGpsFix < 60000) {
            return; // hay GPS reciente: se ignora la ubicación aproximada por red
        }
        last = l;
        lastFixAt = now;
        if (now - lastSent >= intervalMs) send(l);
    }

    private void send(Location l) {
        lastSent = System.currentTimeMillis();
        lastSentFixAt = lastFixAt;
        final JSONObject point = new JSONObject();
        try {
            point.put("lat", l.getLatitude());
            point.put("lng", l.getLongitude());
            point.put("acc", Math.round(l.getAccuracy()));
            if (l.hasSpeed()) point.put("spd", l.getSpeed());
            // Hora de la medición (no la del envío), así una ubicación guardada sin señal conserva su hora real
            point.put("t", l.getTime() > 0 ? l.getTime() : lastSent);
            point.put("src", l.getProvider());
            point.put("int", intervalMs / 1000);
            point.put("name", deviceName);
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) point.put("bat", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        } catch (Exception ignored) { }

        final String id = pushId(lastSent);
        net.execute(() -> {
            String[] item = {id, point.toString()};
            pending.add(item);
            appendPending(item);
            if (pending.size() > MAX_PENDING) {
                while (pending.size() > MAX_PENDING) pending.remove(0);
                rewritePending();
            }
            flush(point);
        });
    }

    /** Envía lo pendiente en lotes, del más antiguo al más nuevo. */
    private void flush(JSONObject newest) {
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

        boolean ok = pending.isEmpty() && http("PUT", base + "/last.json", newest.toString());

        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        saveStatus((ok ? "Último envío: " + time : "Sin internet, guardando y reintentando (" + time + ")")
                + "\nDispositivo: " + deviceName
                + "\nEnviados: " + sentCount + " · Pendientes: " + pending.size()
                + "\nPrecisión: ±" + newest.optInt("acc") + " m · Batería: " + newest.optInt("bat", -1) + "%");
        final int pend = pending.size();
        handler.post(() -> updateNotification(ok
                ? "Enviado " + time + " · ±" + newest.optInt("acc") + " m"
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
        if (lm != null) {
            try { lm.removeUpdates(this); } catch (Exception ignored) { }
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        net.shutdown(); // los pendientes quedan guardados en disco
        saveStatus("Detenido");
        super.onDestroy();
    }

    // Requeridos en Android 8-10 (en versiones nuevas tienen implementación por defecto)
    @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    @Override public void onProviderEnabled(String provider) { }
    @Override public void onProviderDisabled(String provider) { }

    @Override public IBinder onBind(Intent intent) { return null; }
}
