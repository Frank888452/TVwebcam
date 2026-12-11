package com.tvcam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public class MainActivity extends Activity {
    private TextView status, vB, vC, vG;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            status.setText(StreamService.STATUS);
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_main);
        KeepAliveJob.schedule(this);
        status = (TextView) findViewById(R.id.status);
        vB = (TextView) findViewById(R.id.vB);
        vC = (TextView) findViewById(R.id.vC);
        vG = (TextView) findViewById(R.id.vG);

        findViewById(R.id.btnStart).setOnClickListener(v -> { Prefs.setEnabled(this, true); startSvc(); });
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            Prefs.setEnabled(this, false);
            stopService(new Intent(this, StreamService.class));
        });
        findViewById(R.id.btnBatt).setOnClickListener(v -> askBattery());

        bind(R.id.bM, "b", -5, -50, 50, 0);
        bind(R.id.bP, "b", 5, -50, 50, 0);
        bind(R.id.cM, "c", -10, 50, 200, 100);
        bind(R.id.cP, "c", 10, 50, 200, 100);
        bind(R.id.gM, "g", -10, 50, 250, 100);
        bind(R.id.gP, "g", 10, 50, 250, 100);
        refresh();
        findViewById(R.id.btnStart).requestFocus();

        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            afterPerms();
        }
    }

    @Override public void onRequestPermissionsResult(int rc, String[] p, int[] r) { afterPerms(); }

    private void afterPerms() {
        if (Prefs.enabled(this)) startSvc();
        if (!Prefs.sp(this).getBoolean("askedBatt", false)) {
            Prefs.sp(this).edit().putBoolean("askedBatt", true).apply();
            askBattery();
        }
    }

    private void startSvc() {
        Intent i = new Intent(this, StreamService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    private void askBattery() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "Ya tiene permiso de segundo plano", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Throwable t2) {
                Toast.makeText(this, "Este equipo no tiene ese ajuste (no hace falta)", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void bind(int id, final String k, final int d, final int mn, final int mx, final int def) {
        findViewById(id).setOnClickListener(v -> {
            int x = Prefs.get(this, k, def) + d;
            if (x < mn) x = mn;
            if (x > mx) x = mx;
            Prefs.put(this, k, x);
            refresh();
        });
    }

    private void refresh() {
        vB.setText(String.valueOf(Prefs.get(this, "b", 0)));
        vC.setText(Prefs.get(this, "c", 100) + "%");
        vG.setText(String.format(Locale.US, "%.1f", Prefs.get(this, "g", 100) / 100f));
    }

    @Override protected void onResume() { super.onResume(); ui.post(tick); }
    @Override protected void onPause() { super.onPause(); ui.removeCallbacks(tick); }
}
