package com.onyx.depth;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import ai.onnxruntime.OrtSession;

/**
 * Converts a video to 3D in the background. Runs as a foreground service with a progress
 * notification and a wake lock, so it keeps going when you leave the app or turn the screen off.
 * Each finished frame is saved to disk immediately; if Android ever kills the process, the job
 * resumes from the last saved frame.
 *
 * Output: files/video3d/ID.odv  = header + half-float depth keyframes (rows bottom-up)
 *         files/video3d/ID.json = {id, uri, name, w, h, n, fps, duration, quality, created}
 */
public class DepthService extends Service {
    private static final String TAG = "OnyxDepth";
    static final String ACTION_START = "com.onyx.depth.START", ACTION_CANCEL = "com.onyx.depth.CANCEL";
    private static final String CH_WORK = "work", CH_DONE = "done";
    private static final int NOTIF_WORK = 1, NOTIF_DONE = 2;

    /** Live status for the app (null when idle). */
    static volatile JSONObject status;
    private static volatile boolean cancel;
    private Thread worker;
    private PowerManager.WakeLock wake;
    private volatile OrtSession.RunOptions runOpts;

    // Quality presets: keyframes per second, model long side, max seconds.
    static int[] preset(String q) {
        if ("fast".equals(q)) return new int[]{6, 252, 60};
        if ("best".equals(q)) return new int[]{15, 434, 30};
        return new int[]{10, 336, 60};
    }

    static File dir(Context c) { File d = new File(c.getFilesDir(), "video3d"); d.mkdirs(); return d; }
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("jobs", MODE_PRIVATE); }

    /** Queue a conversion (called from the activity while it's in the foreground). */
    static void start(Context c, String id, Uri uri, String name, String quality) {
        try {
            JSONObject job = new JSONObject().put("id", id).put("uri", uri.toString()).put("name", name).put("quality", quality);
            prefs(c).edit().putString("job", job.toString()).commit();
        } catch (Exception ignored) { }
        Intent i = new Intent(c, DepthService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static void requestCancel(Context c) {
        cancel = true;
        prefs(c).edit().remove("job").commit();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel w = new NotificationChannel(CH_WORK, "3D conversion progress", NotificationManager.IMPORTANCE_LOW);
            w.setShowBadge(false);
            nm.createNotificationChannel(w);
            nm.createNotificationChannel(new NotificationChannel(CH_DONE, "3D video ready", NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            requestCancel(this);
            OrtSession.RunOptions ro = runOpts; if (ro != null) try { ro.setTerminate(true); } catch (Exception ignored) { }
            return START_NOT_STICKY;
        }
        // START or a restart by the system after being killed (intent == null): resume the saved job.
        String js = prefs(this).getString("job", null);
        goForeground(progressNotif("Starting…", 0, true));
        if (js == null) { stopSelf(); return START_NOT_STICKY; }
        if (worker == null || !worker.isAlive()) {
            cancel = false;
            worker = new Thread(() -> runJob(js), "onyx-convert");
            worker.start();
        }
        return START_STICKY;
    }

    private void goForeground(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_WORK, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIF_WORK, n);
    }

    private PendingIntent openApp(String videoId) {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (videoId != null) i.putExtra("openVideo", videoId);
        return PendingIntent.getActivity(this, videoId == null ? 0 : videoId.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification progressNotif(String text, int pct, boolean indeterminate) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_WORK) : new Notification.Builder(this);
        PendingIntent cancelPi = PendingIntent.getService(this, 1, new Intent(this, DepthService.class).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE);
        return b.setSmallIcon(R.drawable.ic_notif).setContentTitle("Making 3D video").setContentText(text)
                .setProgress(100, pct, indeterminate).setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(openApp(null))
                .addAction(new Notification.Action.Builder(null, "Cancel", cancelPi).build())
                .build();
    }

    private void notifyProgress(String text, int pct) {
        getSystemService(NotificationManager.class).notify(NOTIF_WORK, progressNotif(text, pct, false));
    }

    private void notifyDone(String id, String name, String text, boolean ok) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_DONE) : new Notification.Builder(this);
        Notification n = b.setSmallIcon(R.drawable.ic_notif).setContentTitle(ok ? "3D video ready" : "3D video failed")
                .setContentText(text).setAutoCancel(true).setContentIntent(openApp(ok ? id : null)).build();
        getSystemService(NotificationManager.class).notify(NOTIF_DONE, n);
    }

    private void emit(JSONObject ev) {
        try { status = "progress".equals(ev.optString("type")) ? ev : null; } catch (Exception ignored) { }
        MainActivity.sendEvent(ev);
    }

    // ---------------------------------------------------------------------------------------

    private void runJob(String jobJson) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND);
        PowerManager pm = getSystemService(PowerManager.class);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OnyxDepth:convert");
        wake.acquire(3 * 60 * 60 * 1000L);
        String id = "?", name = "video";
        MediaMetadataRetriever mmr = null;
        try {
            JSONObject job = new JSONObject(jobJson);
            id = job.getString("id"); name = job.optString("name", "video");
            Uri uri = Uri.parse(job.getString("uri"));
            String quality = job.optString("quality", "balanced");
            int[] p = preset(quality);
            final int fps = p[0], longSide = p[1], maxSec = p[2];

            mmr = new MediaMetadataRetriever();
            mmr.setDataSource(this, uri);
            long durMs = parseL(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            int vw = (int) parseL(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int vh = (int) parseL(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rot = (int) parseL(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (rot == 90 || rot == 270) { int t = vw; vw = vh; vh = t; }
            if (durMs <= 200 || vw <= 0 || vh <= 0) throw new Exception("Could not read this video");
            final float duration = Math.min(durMs / 1000f, maxSec);
            final int n = Math.max(2, Math.round(duration * fps));
            // Model size: long side fixed, short side keeps the shape (multiples of 14).
            int shortSide = Math.max(14, Math.round(longSide * (float) Math.min(vw, vh) / Math.max(vw, vh) / 14f) * 14);
            final int cmw = vw >= vh ? longSide : shortSide, cmh = vw >= vh ? shortSide : longSide;

            AiEngine ai = AiEngine.get(this);
            File raw = new File(dir(this), id + ".raw");
            int[] od = new int[2];
            // Engine: GPU first (not limited by Android's background CPU rules), CPU as fallback.
            // A resumed job keeps the engine it started with, so saved frames stay compatible.
            String engine = job.optString("engine", "");
            GpuRunner gpuEng = null;
            if (!"cpu".equals(engine) && !prefs(this).getBoolean("noGpu", false)) {
                notifyProgress("Preparing GPU…", 0);
                try { gpuEng = GpuRunner.start(this, ai.model(GpuDepth.MODEL), 180_000); }
                catch (Throwable t) {
                    Log.w(TAG, "GPU unavailable, using CPU", t);
                    if ("gpu".equals(engine)) raw.delete();   // frames from a GPU run can't be mixed with CPU ones
                }
            }
            engine = gpuEng != null ? "gpu" : "cpu";
            job.put("engine", engine);
            prefs(this).edit().putString("job", job.toString()).commit();
            final GpuRunner gpu = gpuEng;
            final int mw, mh, ow, oh;
            if (gpu != null) { mw = mh = ow = oh = GpuDepth.S; }
            else {
                mw = cmw; mh = cmh;
                ai.depth(new float[3 * mw * mh], mw, mh, od, null);   // probe output size
                ow = od[0]; oh = od[1];
            }
            final int frameBytes = ow * oh * 4;
            // Resume: keep only whole frames already on disk.
            int done = 0;
            if (raw.exists()) {
                done = (int) Math.min(n, raw.length() / frameBytes);
                try (RandomAccessFile f = new RandomAccessFile(raw, "rw")) { f.setLength((long) done * frameBytes); }
            }
            final int startAt = done;
            Log.i(TAG, "convert " + id + " engine=" + engine + " n=" + n + " model=" + mw + "x" + mh + " out=" + ow + "x" + oh + " resumeAt=" + startAt);

            // Decoder thread → queue → AI (this thread). Decoding the next frame overlaps the AI.
            final MediaMetadataRetriever dec = mmr;
            final BlockingQueue<float[]> q = new ArrayBlockingQueue<>(3);
            final float[] POISON = new float[0];
            final Exception[] decErr = new Exception[1];
            final long[] decMs = {0};
            final int[] produced = {startAt};
            final long[] targets = new long[n];
            for (int i = 0; i < n; i++) targets[i] = (long) (Math.min(duration - 0.02f, i / (float) fps) * 1_000_000L);
            final Uri srcUri = uri; final int rotation = rot;
            Thread decoder = new Thread(() -> {
                try {
                    // 1) Fast path: hardware decoder, one sequential pass.
                    try (FrameSource fs = new FrameSource(this, srcUri, rotation)) {
                        long[] tLast = {System.currentTimeMillis()};
                        fs.run(targets, startAt, mw, mh, (i, chw) -> {
                            decMs[0] += System.currentTimeMillis() - tLast[0];
                            q.put(chw); produced[0] = i + 1;
                            tLast[0] = System.currentTimeMillis();
                        }, () -> cancel);
                    } catch (Exception fast) {
                        if (cancel) throw fast;
                        Log.w(TAG, "fast decoder failed at frame " + produced[0] + ", using fallback", fast);
                        // 2) Fallback: frame grabber (slower, works with anything Android can open).
                        int[] px = new int[mw * mh];
                        for (int i = produced[0]; i < n && !cancel; i++) {
                            long d0 = System.currentTimeMillis();
                            long us = targets[i];
                            Bitmap b = Build.VERSION.SDK_INT >= 27
                                    ? dec.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, mw, mh)
                                    : dec.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST);
                            if (b == null) b = dec.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                            if (b == null) throw new Exception("Could not decode frame " + i);
                            if (b.getWidth() != mw || b.getHeight() != mh) { Bitmap sc = Bitmap.createScaledBitmap(b, mw, mh, true); if (sc != b) b.recycle(); b = sc; }
                            b.getPixels(px, 0, mw, 0, 0, mw, mh); b.recycle();
                            float[] chw = AiEngine.argbToChw(px, mw, mh);
                            decMs[0] += System.currentTimeMillis() - d0;
                            q.put(chw); produced[0] = i + 1;
                        }
                    }
                } catch (Exception e) { decErr[0] = e; }
                try { q.put(POISON); } catch (InterruptedException ignored) { }
            }, "onyx-decode");
            decoder.start();

            long t0 = System.currentTimeMillis(), lastUi = 0, aiMs = 0;
            int k = startAt;
            try (FileOutputStream fos = new FileOutputStream(raw, true); BufferedOutputStream out = new BufferedOutputStream(fos, frameBytes)) {
                ByteBuffer bb = ByteBuffer.allocate(frameBytes).order(ByteOrder.LITTLE_ENDIAN);
                while (true) {
                    float[] in = q.poll(30, TimeUnit.SECONDS);
                    if (in == null) throw new Exception("Video decoder stalled");
                    if (in == POISON) break;
                    if (cancel) break;
                    OrtSession.RunOptions ro = new OrtSession.RunOptions(); runOpts = ro;
                    float[] d;
                    long a0 = System.currentTimeMillis();
                    try {
                        if (gpu != null) {
                            try { d = gpu.run(in); }
                            catch (Throwable g) {
                                // GPU died mid-job: restart this video on the CPU (frames must match).
                                prefs(this).edit().putBoolean("noGpu", true).commit();
                                throw new GpuFailed(g);
                            }
                        } else d = ai.depth(in, mw, mh, od, ro);
                    } finally { runOpts = null; try { ro.close(); } catch (Exception ignored) { } }
                    aiMs += System.currentTimeMillis() - a0;
                    if ((k - startAt) % 10 == 9) Log.i(TAG, "frame " + (k + 1) + "/" + n + " avg decode-wait " + decMs[0] / (k - startAt + 1) + " ms, avg AI " + aiMs / (k - startAt + 1) + " ms");
                    bb.clear(); bb.asFloatBuffer().put(d); out.write(bb.array(), 0, frameBytes);
                    k++;
                    if (k % 8 == 0) { out.flush(); fos.getFD().sync(); }   // checkpoint
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 700 || k == n) {
                        lastUi = now;
                        float per = (now - t0) / (float) Math.max(1, k - startAt);
                        int eta = Math.round(per * (n - k) / 1000f);
                        int pct = Math.round(95f * k / n);
                        notifyProgress(pct + "% · " + fmt(eta) + " left", pct);
                        emit(new JSONObject().put("type", "progress").put("id", id).put("name", name).put("p", k / (float) n * 0.95f).put("eta", eta).put("msPerFrame", Math.round(per)));
                    }
                }
                out.flush();
            }
            decoder.interrupt();
            if (gpu != null) gpu.close();
            if (cancel) { cleanup(id); emit(new JSONObject().put("type", "cancelled").put("id", id)); return; }
            if (decErr[0] != null) throw decErr[0];

            notifyProgress("Smoothing…", 96);
            emit(new JSONObject().put("type", "progress").put("id", id).put("name", name).put("p", 0.96).put("eta", 2).put("stage", "smoothing"));
            finish(raw, new File(dir(this), id + ".odv"), ow, oh, n, fps, duration);
            raw.delete();
            JSONObject meta = new JSONObject().put("id", id).put("uri", uri.toString()).put("name", name).put("w", ow).put("h", oh)
                    .put("n", n).put("fps", fps).put("duration", duration).put("quality", quality).put("created", System.currentTimeMillis())
                    .put("seconds", Math.round((System.currentTimeMillis() - t0) / 1000f));
            try (FileOutputStream f = new FileOutputStream(new File(dir(this), id + ".json"))) { f.write(meta.toString().getBytes("UTF-8")); }
            prefs(this).edit().remove("job").commit();
            notifyDone(id, name, name + " is ready — tap to watch", true);
            emit(new JSONObject().put("type", "done").put("id", id).put("meta", meta));
        } catch (GpuFailed gf) {
            Log.e(TAG, "GPU failed mid-job, restarting on CPU", gf.getCause());
            try {
                new File(dir(this), id + ".raw").delete();
                JSONObject j = new JSONObject(jobJson); j.put("engine", "cpu");
                prefs(this).edit().putString("job", j.toString()).commit();
                if (mmr != null) { try { mmr.release(); } catch (Exception ignored) { } mmr = null; }
                if (wake != null && wake.isHeld()) wake.release();
                runJob(j.toString());
                return;
            } catch (Exception ignored) { }
        } catch (Throwable e) {
            Log.e(TAG, "convert failed", e);
            if (cancel) { cleanup(id); try { emit(new JSONObject().put("type", "cancelled").put("id", id)); } catch (Exception ignored) { } }
            else {
                prefs(this).edit().remove("job").commit();
                cleanup(id);
                notifyDone(id, name, String.valueOf(e.getMessage()), false);
                try { emit(new JSONObject().put("type", "error").put("id", id).put("message", String.valueOf(e.getMessage()))); } catch (Exception ignored) { }
            }
        } finally {
            if (mmr != null) try { mmr.release(); } catch (Exception ignored) { }
            status = null;
            if (wake != null && wake.isHeld()) wake.release();
            stopForeground(true);
            stopSelf();
        }
    }

    static final class GpuFailed extends Exception { GpuFailed(Throwable c) { super(c); } }

    private void cleanup(String id) { new File(dir(this), id + ".raw").delete(); prefs(this).edit().remove("job").commit(); }

    /**
     * Raw float frames → smoothed half-float keyframes: per-frame range smoothed over time (no
     * "pumping"), temporal 3-tap filter that wraps (seamless loop), light spatial clean-up.
     */
    static void finish(File raw, File outFile, int w, int h, int n, int fps, float duration) throws Exception {
        int len = w * h;
        float[] lo = new float[n], hi = new float[n];
        float[] f = new float[len];
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(raw), 1 << 20))) {
            byte[] buf = new byte[len * 4];
            for (int i = 0; i < n; i++) { in.readFully(buf); toFloats(buf, f); float[] r = range(f); lo[i] = r[0]; hi[i] = r[1]; }
        }
        float[] L = smooth(lo), H = smooth(hi);
        File tmp = new File(outFile.getPath() + ".tmp");
        try (RandomAccessFile src = new RandomAccessFile(raw, "r");
             BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 20)) {
            ByteBuffer hdr = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            hdr.put(new byte[]{'O', 'D', 'V', '1'}).putInt(w).putInt(h).putInt(n).putFloat(fps).putFloat(duration).putInt(0).putInt(0);
            out.write(hdr.array());
            byte[] buf = new byte[len * 4];
            float[] prev = normFrame(src, buf, n - 1, len, L, H), cur = normFrame(src, buf, 0, len, L, H), first = cur;
            float[] mix = new float[len];
            ByteBuffer ob = ByteBuffer.allocate(len * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) {
                float[] next = i + 1 < n ? normFrame(src, buf, i + 1, len, L, H) : first;
                for (int p = 0; p < len; p++) mix[p] = 0.25f * prev[p] + 0.5f * cur[p] + 0.25f * next[p];
                float[] s = boxBlur(maxFilter1(mix, w, h), w, h);
                ob.clear();
                for (int y = 0; y < h; y++) { int sr = y * w, dr = (h - 1 - y) * w; for (int x = 0; x < w; x++) ob.putShort((dr + x) * 2, AiEngine.toHalf(s[sr + x])); }
                out.write(ob.array(), 0, len * 2);
                prev = cur; cur = next;
            }
        }
        if (!tmp.renameTo(outFile)) throw new Exception("Could not save the 3D video");
    }

    private static float[] normFrame(RandomAccessFile src, byte[] buf, int i, int len, float[] L, float[] H) throws Exception {
        src.seek((long) i * len * 4); src.readFully(buf);
        float[] f = new float[len]; toFloats(buf, f);
        float lo = L[i], rg = Math.max(1e-6f, H[i] - L[i]);
        for (int p = 0; p < len; p++) f[p] = Math.min(1f, Math.max(0f, (f[p] - lo) / rg));
        return f;
    }
    private static void toFloats(byte[] b, float[] f) { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(f); }
    private static float[] range(float[] d) {
        int step = Math.max(1, d.length / 4000), m = 0; float[] s = new float[d.length / step + 1];
        for (int i = 0; i < d.length; i += step) s[m++] = d[i];
        float[] t = Arrays.copyOf(s, m); Arrays.sort(t);
        return new float[]{t[(int) (m * 0.01f)], t[Math.min(m - 1, (int) (m * 0.995f))]};
    }
    private static float[] smooth(float[] a) {
        float[] o = new float[a.length];
        for (int i = 0; i < a.length; i++) { float s = 0; int c = 0; for (int k = -5; k <= 5; k++) { int j = i + k; if (j >= 0 && j < a.length) { s += a[j]; c++; } } o[i] = s / c; }
        return o;
    }
    private static float[] maxFilter1(float[] a, int w, int h) {
        float[] t = new float[a.length], o = new float[a.length];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int i = y * w + x; float m = a[i]; if (x > 0) m = Math.max(m, a[i - 1]); if (x < w - 1) m = Math.max(m, a[i + 1]); t[i] = m; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int i = y * w + x; float m = t[i]; if (y > 0) m = Math.max(m, t[i - w]); if (y < h - 1) m = Math.max(m, t[i + w]); o[i] = m; }
        return o;
    }
    private static float[] boxBlur(float[] a, int w, int h) {
        float[] t = new float[a.length], o = new float[a.length];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int i = y * w + x; t[i] = (a[y * w + Math.max(0, x - 1)] + a[i] + a[y * w + Math.min(w - 1, x + 1)]) / 3f; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int i = y * w + x; o[i] = (t[Math.max(0, y - 1) * w + x] + t[i] + t[Math.min(h - 1, y + 1) * w + x]) / 3f; }
        return o;
    }

    private static long parseL(String s) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; } }
    private static String fmt(int s) { return s >= 90 ? Math.round(s / 60f) + " min" : s + " s"; }

    /** All finished 3D videos, newest first. */
    static JSONArray list(Context c) {
        File[] fs = dir(c).listFiles((d, nm) -> nm.endsWith(".json"));
        JSONArray a = new JSONArray();
        if (fs == null) return a;
        Arrays.sort(fs, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        for (File f : fs) {
            try {
                if (!new File(dir(c), f.getName().replace(".json", ".odv")).exists()) continue;
                byte[] b = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) { int r = 0; while (r < b.length) { int k = in.read(b, r, b.length - r); if (k < 0) break; r += k; } }
                a.put(new JSONObject(new String(b, "UTF-8")));
            } catch (Exception ignored) { }
        }
        return a;
    }

    static JSONObject meta(Context c, String id) {
        try {
            File f = new File(dir(c), id + ".json");
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) { int r = 0; while (r < b.length) { int k = in.read(b, r, b.length - r); if (k < 0) break; r += k; } }
            return new JSONObject(new String(b, "UTF-8"));
        } catch (Exception e) { return null; }
    }
}
