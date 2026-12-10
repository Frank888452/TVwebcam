package com.tvcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class StreamService extends Service
        implements Camera.PreviewCallback, SharedPreferences.OnSharedPreferenceChangeListener {

    public static volatile String STATUS = "Detenido";
    private static final String CH = "tvcam";

    private Camera camera;
    private SurfaceTexture tex;
    private HandlerThread ht;
    private Handler h;
    private ExecutorService net;
    private PowerManager.WakeLock wl;
    private WifiManager.WifiLock wifi;

    private volatile boolean running, uploading, camOk, opening;
    private volatile long lastCb, lastSent, lastViewerChange;
    private volatile String camMsg = "", netMsg = "";
    private volatile byte[] lut;
    private double lastViewerVal = -1;
    private int seq, pw, ph, fps, intervalMs, quality;
    private String base, room;
    private boolean onlyWatching;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        startForeground(1, buildNotif());
        if (!running) start();
        return START_STICKY;
    }

    private void start() {
        running = true;
        base = getString(R.string.firebase_url).trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        room = sha(getString(R.string.password).trim());
        fps = Math.max(1, getResources().getInteger(R.integer.fps));
        intervalMs = 1000 / fps;
        quality = getResources().getInteger(R.integer.jpeg_quality);
        onlyWatching = getResources().getBoolean(R.bool.only_when_watching);

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvcam:stream");
            wl.acquire();
        } catch (Throwable t) { }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "tvcam");
            wifi.acquire();
        } catch (Throwable t) { }

        rebuildLut();
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(this);

        ht = new HandlerThread("cam");
        ht.start();
        h = new Handler(ht.getLooper());
        net = Executors.newSingleThreadExecutor();
        new Thread(supervisor, "sup").start();
    }

    // Revisa cada 3 s: reabre la camara si falla o se cuelga, consulta si hay alguien mirando
    private final Runnable supervisor = new Runnable() {
        @Override public void run() {
            while (running) {
                try {
                    long now = SystemClock.elapsedRealtime();
                    if (camOk && now - lastCb > 20000) h.post(new Runnable() { public void run() { closeCamera(); } });
                    if (!camOk && !opening) {
                        opening = true;
                        h.post(new Runnable() { public void run() { openCamera(); } });
                    }
                    if (onlyWatching) pollViewer();
                    updateStatus();
                } catch (Throwable t) { }
                try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
            }
        }
    };

    private void openCamera() {
        try {
            closeCamera();
            int n = Camera.getNumberOfCameras();
            if (n == 0) { camMsg = "No se detecta ninguna camara"; return; }
            Camera c = null;
            for (int id = 0; id < n && c == null; id++) {
                try { c = Camera.open(id); }
                catch (Throwable t) { camMsg = "Camara " + id + " ocupada o sin permiso"; }
            }
            if (c == null) return;

            Camera.Parameters p = c.getParameters();
            int tw = getResources().getInteger(R.integer.width);
            int th = getResources().getInteger(R.integer.height);
            Camera.Size best = null;
            long bestD = Long.MAX_VALUE;
            for (Camera.Size s : p.getSupportedPreviewSizes()) {
                long d = Math.abs((long) s.width * s.height - (long) tw * th);
                if (Math.abs(s.width * 9 - s.height * 16) > 100) d += 100000000L; // prefiere 16:9
                if (d < bestD) { bestD = d; best = s; }
            }
            if (best != null) p.setPreviewSize(best.width, best.height);
            try {
                int target = fps * 1000;
                int[] pick = null;
                for (int[] r : p.getSupportedPreviewFpsRange()) {
                    if (r[1] >= target && (pick == null || r[1] < pick[1])) pick = r;
                }
                if (pick != null) p.setPreviewFpsRange(pick[0], pick[1]);
            } catch (Throwable t) { }
            p.setPreviewFormat(ImageFormat.NV21);
            try { c.setParameters(p); } catch (Throwable t) { }

            Camera.Size s = c.getParameters().getPreviewSize();
            pw = s.width; ph = s.height;
            int bs = pw * ph * 3 / 2;
            c.addCallbackBuffer(new byte[bs]);
            c.addCallbackBuffer(new byte[bs]);
            tex = new SurfaceTexture(10);
            c.setPreviewTexture(tex);
            c.setPreviewCallbackWithBuffer(this);
            c.startPreview();
            camera = c;
            lastCb = SystemClock.elapsedRealtime();
            camMsg = "";
            camOk = true;
        } catch (Throwable t) {
            camMsg = "Error de camara: " + t.getMessage();
            closeCamera();
        } finally {
            opening = false;
        }
    }

    private void closeCamera() {
        camOk = false;
        if (camera != null) {
            try { camera.setPreviewCallbackWithBuffer(null); camera.stopPreview(); } catch (Throwable t) { }
            try { camera.release(); } catch (Throwable t) { }
            camera = null;
        }
        if (tex != null) { try { tex.release(); } catch (Throwable t) { } tex = null; }
    }

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        long now = SystemClock.elapsedRealtime();
        lastCb = now;
        try {
            if (now - lastSent >= intervalMs && !uploading && shouldSend(now) && data.length >= pw * ph * 3 / 2) {
                lastSent = now;
                byte[] l = lut;
                if (l != null) {
                    int n = pw * ph;
                    for (int i = 0; i < n; i++) data[i] = l[data[i] & 0xFF]; // solo luminancia: muy liviano
                }
                YuvImage y = new YuvImage(data, ImageFormat.NV21, pw, ph, null);
                ByteArrayOutputStream bo = new ByteArrayOutputStream(16384);
                y.compressToJpeg(new Rect(0, 0, pw, ph), quality, bo);
                final byte[] jpg = bo.toByteArray();
                uploading = true;
                net.execute(new Runnable() {
                    public void run() { try { upload(jpg); } finally { uploading = false; } }
                });
            }
        } catch (Throwable t) { uploading = false; }
        try { cam.addCallbackBuffer(data); } catch (Throwable t) { }
    }

    private boolean shouldSend(long now) {
        return !onlyWatching || now - lastViewerChange < 15000;
    }

    private void pollViewer() {
        try {
            String r = http("GET", base + "/cam/" + room + "/viewer.json", null).trim();
            double v = (r.isEmpty() || r.equals("null")) ? -1 : Double.parseDouble(r);
            if (v != lastViewerVal) {
                lastViewerVal = v;
                lastViewerChange = SystemClock.elapsedRealtime();
            }
            netMsg = "";
        } catch (Throwable t) {
            netMsg = "Sin conexion con la base: " + t.getMessage();
        }
    }

    private void upload(byte[] jpg) {
        try {
            String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
            http("PUT", base + "/cam/" + room + "/frame.json",
                    "{\"n\":" + (++seq) + ",\"d\":\"" + b64 + "\"}");
            netMsg = "";
        } catch (Throwable t) {
            netMsg = "Error al enviar: " + t.getMessage();
        }
    }

    private void updateStatus() {
        long now = SystemClock.elapsedRealtime();
        String s;
        if (!camOk) s = "Camara: " + (camMsg.isEmpty() ? "buscando..." : camMsg);
        else if (!shouldSend(now)) s = "Camara OK (" + pw + "x" + ph + ") - esperando que alguien mire";
        else s = "TRANSMITIENDO (" + pw + "x" + ph + ")";
        if (!netMsg.isEmpty()) s += "\n" + netMsg;
        STATUS = s;
    }

    private static String http(String method, String url, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod(method);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream o = c.getOutputStream();
                o.write(body.getBytes("UTF-8"));
                o.close();
            }
            int code = c.getResponseCode();
            InputStream is = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[2048];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                is.close();
            }
            if (code >= 400) throw new IOException("HTTP " + code);
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void rebuildLut() {
        int b = Prefs.get(this, "b", 0), c = Prefs.get(this, "c", 100), g = Prefs.get(this, "g", 100);
        if (b == 0 && c == 100 && g == 100) { lut = null; return; }
        byte[] l = new byte[256];
        float br = b / 100f, ct = c / 100f, gm = g / 100f;
        for (int i = 0; i < 256; i++) {
            float v = i / 255f;
            v = (v - 0.5f) * ct + 0.5f + br;
            if (v < 0) v = 0;
            if (v > 1) v = 1;
            v = (float) Math.pow(v, 1.0 / gm);
            l[i] = (byte) Math.round(v * 255f);
        }
        lut = l;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sp, String key) { rebuildLut(); }

    static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { return "x"; }
    }

    private Notification buildNotif() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, "TV Cam", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CH);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return b.setContentTitle("TV Cam").setContentText("Camara activa")
                .setSmallIcon(R.drawable.ic_launcher).setContentIntent(pi).build();
    }

    @Override
    public void onDestroy() {
        running = false;
        STATUS = "Detenido";
        try { Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(this); } catch (Throwable t) { }
        if (h != null) h.post(new Runnable() { public void run() { closeCamera(); } });
        if (ht != null) ht.quitSafely();
        if (net != null) net.shutdown();
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable t) { }
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Throwable t) { }
        super.onDestroy();
    }
}
