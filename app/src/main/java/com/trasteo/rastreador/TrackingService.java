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

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servicio en primer plano: sigue leyendo el GPS y enviando coordenadas
 * aunque la pantalla esté apagada o la app cerrada.
 */
public class TrackingService extends Service implements LocationListener {

    private static final String CHANNEL = "rastreo";
    private static final int NOTIF_ID = 1;
    private static final int MAX_PENDING = 5000;

    private LocationManager lm;
    private Location last;
    private long lastGpsFix = 0;
    private long lastSent = 0;
    private long intervalMs = 30000;
    private String db, key;
    private boolean started = false;
    private int sentCount = 0;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final List<JSONObject> pending = new ArrayList<>(); // solo se usa en el hilo "net"
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;

    // Envía periódicamente aunque el celular no se mueva
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (last != null && System.currentTimeMillis() - lastSent >= intervalMs) send(last);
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
            saveStatus("No se pudo iniciar el servicio: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rastreador:gps");
            wakeLock.acquire(24 * 60 * 60 * 1000L);
        }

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
            return; // hay GPS reciente, se ignora la ubicación aproximada por red
        }
        last = l;
        if (now - lastSent >= intervalMs) send(l);
    }

    private void send(Location l) {
        lastSent = System.currentTimeMillis();
        final JSONObject point = new JSONObject();
        try {
            point.put("lat", l.getLatitude());
            point.put("lng", l.getLongitude());
            point.put("acc", Math.round(l.getAccuracy()));
            if (l.hasSpeed()) point.put("spd", l.getSpeed());
            point.put("t", lastSent);
            point.put("src", l.getProvider());
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) point.put("bat", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        } catch (Exception ignored) { }

        net.execute(() -> {
            pending.add(point);
            while (pending.size() > MAX_PENDING) pending.remove(0);
            flush(point);
        });
    }

    /** Envía en orden todo lo que esté pendiente; si falla, lo guarda para el siguiente intento. */
    private void flush(JSONObject newest) {
        String base;
        try {
            base = db + "/track/" + URLEncoder.encode(key, "UTF-8");
        } catch (Exception e) { return; }

        while (!pending.isEmpty()) {
            JSONObject p = pending.get(0);
            if (!http("POST", base + "/history.json", p.toString())) break;
            pending.remove(0);
            sentCount++;
        }
        boolean ok = pending.isEmpty() && http("PUT", base + "/last.json", newest.toString());

        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        String msg = (ok ? "Último envío: " + time : "Sin internet, reintentando (" + time + ")")
                + "\nEnviados: " + sentCount + " · Pendientes: " + pending.size()
                + "\nPrecisión: ±" + newest.optInt("acc") + " m · Batería: " + newest.optInt("bat", -1) + "%";
        saveStatus(msg);
        handler.post(() -> updateNotification(ok
                ? "Enviado " + time + " · ±" + newest.optInt("acc") + " m"
                : "Sin internet · " + pending.size() + " pendientes"));
    }

    private boolean http(String method, String url, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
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
                .setContentTitle("Rastreando trasteo")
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
        net.shutdown();
        saveStatus("Detenido");
        super.onDestroy();
    }

    // Requeridos en Android 8-10 (en versiones nuevas tienen implementación por defecto)
    @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    @Override public void onProviderEnabled(String provider) { }
    @Override public void onProviderDisabled(String provider) { }

    @Override public IBinder onBind(Intent intent) { return null; }
}
