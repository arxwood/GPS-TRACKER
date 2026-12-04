package com.trasteo.rastreador;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Vuelve a iniciar el rastreo después de reiniciar el celular, si estaba activo. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) return;

        boolean running = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                .getBoolean("running", false);
        if (!running) return;
        try {
            context.startForegroundService(new Intent(context, TrackingService.class));
        } catch (Exception ignored) {
            // Si Android no lo permite, el usuario puede abrir la app y pulsar Iniciar.
        }
    }
}
