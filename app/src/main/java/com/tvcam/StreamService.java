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

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class StreamService extends Service
        implements Camera.PreviewCallback, SharedPreferences.OnSharedPreferenceChangeListener {

    public static volatile String STATUS = "Detenido";
    private static final String CH = "tvcam";

    // Valores por defecto. Despues se controlan desde la pagina web (se guardan en el equipo).
    private static final boolean DEF_NIGHT = false, DEF_DENOISE = true, DEF_AUTO = true;
    private volatile boolean optNight, optDenoise, optAuto;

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
    private volatile byte[] userLut;
    private double lastViewerVal = -1;
    private int seq, pw, ph, fps, intervalMs, quality;
    private String base, room;
    private boolean onlyWatching;

    // Estado del procesado de imagen
    private byte[] prevY;
    private long lastProc;
    private final int[] hist = new int[256];
    private final byte[] autoL = new byte[256];
    private final byte[] comb = new byte[256];
    private boolean autoInit;
    private float aLo, aHi, aG = 1f;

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
        SharedPreferences sp0 = Prefs.sp(this);
        optNight = false; // modo noche desactivado (dejaba la imagen negra)
        optDenoise = sp0.getBoolean("o_denoise", DEF_DENOISE);
        optAuto = sp0.getBoolean("o_auto", DEF_AUTO);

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

        KeepAliveJob.schedule(this);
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
                    pollConfig();
                    updateStatus();
                } catch (Throwable t) { }
                try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
            }
        }
    };

    private interface Mod { void apply(Camera.Parameters p) throws Throwable; }

    // Aplica un ajuste de camara por separado: si falla uno, no arruina los demas
    private static void tweak(Camera c, Mod m) {
        try {
            Camera.Parameters p = c.getParameters();
            m.apply(p);
            c.setParameters(p);
        } catch (Throwable t) { }
    }

    private void openCamera() {
        try {
            closeCamera();
            int n = Camera.getNumberOfCameras();
            if (n == 0) { camMsg = "No se detecta ninguna camara"; return; }
            Camera c0 = null;
            for (int id = 0; id < n && c0 == null; id++) {
                try { c0 = Camera.open(id); }
                catch (Throwable t) { camMsg = "Camara " + id + " ocupada o sin permiso"; }
            }
            if (c0 == null) return;
            final Camera cm = c0;
            final int tw = getResources().getInteger(R.integer.width);
            final int th = getResources().getInteger(R.integer.height);
            final int target = fps * 1000;

            // 1) modo noche (primero, porque puede reiniciar otros parametros)
            if (optNight) {
                tweak(cm, q -> {
                    List<String> sm = q.getSupportedSceneModes();
                    if (sm != null && sm.contains(Camera.Parameters.SCENE_MODE_NIGHT))
                        q.setSceneMode(Camera.Parameters.SCENE_MODE_NIGHT);
                });
            }
            // 2) tamano de preview: el mas cercano al pedido, prefiriendo 16:9
            tweak(cm, q -> {
                Camera.Size best = null;
                long bd = Long.MAX_VALUE;
                for (Camera.Size sz : q.getSupportedPreviewSizes()) {
                    long dd = Math.abs((long) sz.width * sz.height - (long) tw * th);
                    if (Math.abs(sz.width * 9 - sz.height * 16) > 100) dd += 100000000L;
                    if (dd < bd) { bd = dd; best = sz; }
                }
                if (best != null) q.setPreviewSize(best.width, best.height);
                q.setPreviewFormat(ImageFormat.NV21);
            });
            // 3) rango de fps amplio: con poca luz la camara puede tomarse mas tiempo por cuadro
            tweak(cm, q -> {
                int[] pick = null;
                for (int[] r : q.getSupportedPreviewFpsRange()) {
                    if (r[1] >= target && r[1] <= 30000
                            && (pick == null || r[0] < pick[0] || (r[0] == pick[0] && r[1] < pick[1]))) pick = r;
                }
                if (pick != null) q.setPreviewFpsRange(pick[0], pick[1]);
            });
            // 4) mas exposicion (compensacion al ~50% del maximo)
            tweak(cm, q -> {
                int mx = q.getMaxExposureCompensation();
                if (mx > 0) q.setExposureCompensation(Math.round(mx * 0.5f));
                if (q.isAutoExposureLockSupported()) q.setAutoExposureLock(false);
            });
            // 5) anti-parpadeo de luces (red de 50 Hz en Argentina)
            tweak(cm, q -> {
                List<String> ab = q.getSupportedAntibanding();
                if (ab != null && ab.contains(Camera.Parameters.ANTIBANDING_50HZ))
                    q.setAntibanding(Camera.Parameters.ANTIBANDING_50HZ);
            });
            // 6) enfoque continuo
            tweak(cm, q -> {
                List<String> fm = q.getSupportedFocusModes();
                if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO))
                    q.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            });

            Camera.Size s = cm.getParameters().getPreviewSize();
            pw = s.width;
            ph = s.height;
            int bs = pw * ph * 3 / 2;
            cm.addCallbackBuffer(new byte[bs]);
            cm.addCallbackBuffer(new byte[bs]);
            tex = new SurfaceTexture(10);
            cm.setPreviewTexture(tex);
            cm.setPreviewCallbackWithBuffer(this);
            cm.startPreview();
            camera = cm;
            prevY = null;
            autoInit = false;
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
            if (now - lastSent >= intervalMs && !uploading && shouldSend(now)
                    && data.length >= pw * ph * 3 / 2) {
                lastSent = now;
                process(data, pw * ph, now);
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

    // Trabaja solo sobre la luminancia (Y): quita ruido, estira niveles y aplica los ajustes del usuario
    private void process(byte[] d, int n, long now) {
        boolean fresh = false;
        if (prevY == null || prevY.length != n || now - lastProc > 2000) {
            if (prevY == null || prevY.length != n) prevY = new byte[n];
            System.arraycopy(d, 0, prevY, 0, n);
            fresh = true;
        }
        lastProc = now;

        // 1) Reduccion de ruido temporal: si el pixel casi no cambio, se promedia con el cuadro anterior
        if (optDenoise && !fresh) {
            byte[] pv = prevY;
            for (int i = 0; i < n; i++) {
                int c = d[i] & 0xFF, p = pv[i] & 0xFF;
                int df = c - p;
                int ad = df < 0 ? -df : df;
                // peso del cuadro nuevo (sobre 256): mitad si casi no cambio, 100% si hay movimiento (sin escalones)
                int w = ad >= 24 ? 256 : 128 + ad * 5;
                int o = p + (df * w + (df >= 0 ? 128 : -128)) / 256;
                pv[i] = (byte) o;
                d[i] = (byte) o;
            }
        }

        // 2) Niveles automaticos
        byte[] a = null;
        if (optAuto) {
            Arrays.fill(hist, 0);
            for (int i = 0; i < n; i += 4) hist[d[i] & 0xFF]++;
            a = buildAuto((n + 3) / 4);
        }

        // 3) Combinar con los ajustes manuales (D-pad) y aplicar
        byte[] u = userLut;
        byte[] f;
        if (a == null) f = u;
        else if (u == null) f = a;
        else {
            for (int i = 0; i < 256; i++) comb[i] = u[a[i] & 0xFF];
            f = comb;
        }
        if (f != null) {
            for (int i = 0; i < n; i++) d[i] = f[d[i] & 0xFF];
        }

        // Al levantar las sombras los colores quedan lavados: se refuerza un poco la saturacion (V/U)
        if (optAuto) {
            int gain = (int) ((1f + 0.35f * (aG - 1f)) * 256f);
            if (gain > 262) {
                int end = n + n / 2;
                for (int i = n; i < end; i++) {
                    int v = ((d[i] & 0xFF) - 128) * gain >> 8;
                    if (v < -128) v = -128;
                    if (v > 127) v = 127;
                    d[i] = (byte) (v + 128);
                }
            }
        }
    }

    private byte[] buildAuto(int total) {
        // Punto negro: percentil 0.5% (tope 50). Los blancos NO se estiran para no quemarlos.
        int t1 = total / 200;
        int cum = 0, lo = 0;
        for (int i = 0; i < 256; i++) {
            cum += hist[i];
            if (cum >= t1) { lo = i; break; }
        }
        if (lo > 50) lo = 50;
        if (!autoInit) aLo = lo; else aLo += (lo - aLo) * 0.1f;
        float range = 255f - aLo;

        double sum = 0;
        for (int i = 0; i < 256; i++) {
            float v = (i - aLo) / range;
            if (v < 0) v = 0;
            sum += hist[i] * v;
        }
        float mean = (float) (sum / Math.max(1, total));
        float g = 1f;
        if (mean > 0.01f && mean < 0.40f) g = (float) (Math.log(mean) / Math.log(0.40));
        if (g < 1f) g = 1f;
        if (g > 2.2f) g = 2.2f;
        if (!autoInit) { aG = g; autoInit = true; }
        else aG += (g - aG) * 0.1f;

        // Curva gamma con tramo lineal en las sombras: levanta la luz sin amplificar tanto el ruido
        final float t = 0.06f;
        final float slope = (float) Math.pow(t, 1.0 / aG) / t;
        for (int i = 0; i < 256; i++) {
            float v = (i - aLo) / range;
            if (v < 0) v = 0;
            float o = v < t ? v * slope : (float) Math.pow(v, 1.0 / aG);
            if (o > 1) o = 1;
            autoL[i] = (byte) Math.round(o * 255f);
        }
        return autoL;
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

    // Lee las opciones que se eligen desde la pagina (auto / ruido / noche)
    private void pollConfig() {
        try {
            String r = http("GET", base + "/cam/" + room + "/config.json", null).trim();
            if (r.isEmpty() || r.equals("null")) return;
            JSONObject o = new JSONObject(r);
            boolean a = o.optBoolean("auto", optAuto);
            boolean d = o.optBoolean("denoise", optDenoise);
            boolean n = false; // el modo noche ya no se usa
            if (a == optAuto && d == optDenoise && n == optNight) return;
            boolean nightChanged = n != optNight;
            optAuto = a; optDenoise = d; optNight = n;
            Prefs.sp(this).edit().putBoolean("o_auto", a).putBoolean("o_denoise", d)
                    .putBoolean("o_night", n).apply();
            // el modo noche se aplica al abrir la camara: se reinicia (corte de ~5 s)
            if (nightChanged && h != null) h.post(new Runnable() { public void run() { closeCamera(); } });
        } catch (Throwable t) { }
    }

    private void upload(byte[] jpg) {
        try {
            String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
            http("PUT", base + "/cam/" + room + "/frame.json?print=silent",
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
        if (b == 0 && c == 100 && g == 100) { userLut = null; return; }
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
        userLut = l;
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
