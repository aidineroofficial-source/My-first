package com.onyx.depth;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Native AI engine: ONNX Runtime on several CPU cores (WebView only allows one).
 * Runs Depth Anything V2 (depth) and LaMa (fills in what's hidden behind the subject).
 * Sessions are shared and thread-safe; heavy work runs on dedicated executors.
 */
public final class AiEngine {
    private static final String TAG = "OnyxDepth";
    static final String DEPTH_MODEL = "depth_anything_v2_small_q8.onnx";
    static final String FILL_MODEL = "lama_inpaint.onnx";
    static final String MATTE_MODEL = "modnet_matte.onnx";
    private static final float[] MEAN = {0.485f, 0.456f, 0.406f}, STD = {0.229f, 0.224f, 0.225f};

    private static AiEngine inst;
    public static synchronized AiEngine get(Context c) {
        if (inst == null) inst = new AiEngine(c.getApplicationContext());
        return inst;
    }

    private final Context ctx;
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private OrtSession depth, fill, matte;
    /** Photo depth jobs (fast, never wait behind a fill). */
    final ExecutorService depthExec = Executors.newSingleThreadExecutor();
    /** Background fill jobs (slow, cancellable). */
    final ExecutorService fillExec = Executors.newSingleThreadExecutor();
    private volatile OrtSession.RunOptions fillRun;
    private volatile int fillGen = 0;

    private AiEngine(Context c) {
        ctx = c;
        forcedThreads = c.getSharedPreferences("ai", Context.MODE_PRIVATE).getInt("threads", 0);
    }

    /** Thread count: tuned by bench() on the device (saved), else half the cores (max 4). */
    static volatile int forcedThreads = 0;
    static int threads() {
        if (forcedThreads > 0) return forcedThreads;
        return Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    }

    /** Time the depth model at w×h with a given thread count (fresh session). Returns median ms. */
    long bench(int threads, int w, int h, int runs) throws Exception {
        File src = model(DEPTH_MODEL);
        OrtSession.SessionOptions so = new OrtSession.SessionOptions();
        so.setIntraOpNumThreads(threads);
        so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT);
        try (OrtSession s = env.createSession(src.getAbsolutePath(), so)) {
            float[] in = new float[3 * w * h];
            String name = s.getInputNames().iterator().next();
            long[] t = new long[runs];
            for (int r = -1; r < runs; r++) {
                long t0 = System.nanoTime();
                try (OnnxTensor x = OnnxTensor.createTensor(env, FloatBuffer.wrap(in), new long[]{1, 3, h, w});
                     OrtSession.Result res = s.run(Collections.singletonMap(name, x))) { }
                if (r >= 0) t[r] = (System.nanoTime() - t0) / 1_000_000;
            }
            java.util.Arrays.sort(t);
            return t[runs / 2];
        }
    }

    /** Use a thread count from now on (reloads the depth model). */
    synchronized void setThreads(int n) {
        forcedThreads = n;
        if (depth != null) { try { depth.close(); } catch (Exception ignored) { } depth = null; }
        ctx.getSharedPreferences("ai", Context.MODE_PRIVATE).edit().putInt("threads", n).apply();
    }

    File model(String name) throws IOException {
        File dir = new File(ctx.getFilesDir(), "models");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        // Developer hook: a file named override_<model> (pushed with adb) is used instead.
        File ov = new File(dir, "override_" + name);
        if (ov.exists()) { Log.w(TAG, "using override model " + ov); return ov; }
        File f = new File(dir, name);
        long want;
        try (AssetFileDescriptor fd = ctx.getAssets().openFd("www/models/" + name)) { want = fd.getLength(); }
        if (f.exists() && f.length() == want) return f;
        File tmp = new File(dir, name + ".tmp");
        try (InputStream in = ctx.getAssets().open("www/models/" + name); OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 20]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        if (!tmp.renameTo(f)) throw new IOException("rename failed");
        return f;
    }

    /**
     * The first load optimises the graph (slow for the fill model: ~10 s) and saves the result;
     * later loads read the pre-optimised copy, which is much faster.
     */
    private OrtSession open(String name) throws Exception {
        File src = model(name);
        File opt = new File(src.getParentFile(), name + ".opt-" + src.length() + ".onnx");
        long t0 = System.currentTimeMillis();
        if (opt.exists()) {
            try {
                OrtSession s = env.createSession(opt.getAbsolutePath(), options(null, OrtSession.SessionOptions.OptLevel.BASIC_OPT));
                Log.i(TAG, "loaded " + name + " (cached) in " + (System.currentTimeMillis() - t0) + " ms, threads=" + threads());
                return s;
            } catch (Exception e) { Log.w(TAG, "cached model unusable, rebuilding", e); opt.delete(); }
        }
        OrtSession s = env.createSession(src.getAbsolutePath(), options(opt.getAbsolutePath(), OrtSession.SessionOptions.OptLevel.EXTENDED_OPT));
        Log.i(TAG, "loaded " + name + " in " + (System.currentTimeMillis() - t0) + " ms, threads=" + threads());
        return s;
    }

    private OrtSession.SessionOptions options(String saveTo, OrtSession.SessionOptions.OptLevel level) throws Exception {
        OrtSession.SessionOptions so = new OrtSession.SessionOptions();
        so.setIntraOpNumThreads(threads());
        so.setOptimizationLevel(level);
        if (saveTo != null) so.setOptimizedModelFilePath(saveTo);
        return so;
    }

    synchronized OrtSession depthSession() throws Exception { if (depth == null) depth = open(DEPTH_MODEL); return depth; }
    synchronized OrtSession fillSession() throws Exception { if (fill == null) fill = open(FILL_MODEL); return fill; }
    synchronized OrtSession matteSession() throws Exception { if (matte == null) matte = open(MATTE_MODEL); return matte; }

    /** MODNet portrait matte for packed RGB (w, h multiples of 32). Returns alpha 0..1, w×h. */
    public float[] matte(byte[] rgb, int w, int h) throws Exception {
        int n = w * h; float[] in = new float[3 * n];
        for (int i = 0; i < n; i++) for (int c = 0; c < 3; c++) in[i + c * n] = ((rgb[i * 3 + c] & 0xFF) / 255f - 0.5f) / 0.5f;
        OrtSession s = matteSession();
        try (OnnxTensor t = OnnxTensor.createTensor(env, FloatBuffer.wrap(in), new long[]{1, 3, h, w});
             OrtSession.Result r = s.run(Collections.singletonMap(s.getInputNames().iterator().next(), t))) {
            FloatBuffer fb = ((OnnxTensor) r.get(0)).getFloatBuffer();
            float[] out = new float[fb.remaining()]; fb.get(out); return out;
        }
    }

    public synchronized void releaseFill() {
        if (fill != null) { try { fill.close(); } catch (Exception ignored) { } fill = null; }
    }

    /** Normalised CHW float input from packed RGB bytes. */
    static float[] rgbToChw(byte[] rgb, int w, int h) {
        int n = w * h; float[] in = new float[3 * n];
        for (int i = 0; i < n; i++) for (int c = 0; c < 3; c++)
            in[i + c * n] = ((rgb[i * 3 + c] & 0xFF) / 255f - MEAN[c]) / STD[c];
        return in;
    }

    /** Normalised CHW float input from ARGB pixels (Bitmap.getPixels). */
    static float[] argbToChw(int[] px, int w, int h) {
        int n = w * h; float[] in = new float[3 * n];
        for (int i = 0; i < n; i++) {
            int p = px[i];
            in[i] = (((p >> 16) & 0xFF) / 255f - MEAN[0]) / STD[0];
            in[i + n] = (((p >> 8) & 0xFF) / 255f - MEAN[1]) / STD[1];
            in[i + 2 * n] = ((p & 0xFF) / 255f - MEAN[2]) / STD[2];
        }
        return in;
    }

    /** Depth for a normalised CHW image. outDims receives {width, height}. */
    public float[] depth(float[] chw, int w, int h, int[] outDims, OrtSession.RunOptions ro) throws Exception {
        OrtSession s = depthSession();
        String in = s.getInputNames().iterator().next();
        try (OnnxTensor t = OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), new long[]{1, 3, h, w})) {
            Map<String, OnnxTensor> feeds = Collections.singletonMap(in, t);
            try (OrtSession.Result r = ro == null ? s.run(feeds) : s.run(feeds, ro)) {
                OnnxTensor o = (OnnxTensor) r.get(0);
                long[] shp = o.getInfo().getShape();
                FloatBuffer fb = o.getFloatBuffer();
                float[] out = new float[fb.remaining()]; fb.get(out);
                outDims[0] = (int) shp[shp.length - 1]; outDims[1] = (int) shp[shp.length - 2];
                return out;
            }
        }
    }

    public void cancelFill() {
        fillGen++;
        OrtSession.RunOptions ro = fillRun;
        if (ro != null) { try { ro.setTerminate(true); } catch (Exception ignored) { } }
    }

    int fillGeneration() { return fillGen; }

    /** LaMa: 512×512 RGB + mask (non-zero = fill). Returns 512×512 RGB bytes, or null if cancelled. */
    public byte[] fill(byte[] rgb, byte[] mask, int gen) throws Exception {
        if (gen != fillGen) return null;
        final int S = 512, n = S * S;
        float[] img = new float[3 * n], m = new float[n];
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 3; c++) img[i + c * n] = (rgb[i * 3 + c] & 0xFF) / 255f;
            m[i] = mask[i] != 0 ? 1f : 0f;
        }
        OrtSession s = fillSession();
        OrtSession.RunOptions ro = new OrtSession.RunOptions();
        fillRun = ro;
        try (OnnxTensor ti = OnnxTensor.createTensor(env, FloatBuffer.wrap(img), new long[]{1, 3, S, S});
             OnnxTensor tm = OnnxTensor.createTensor(env, FloatBuffer.wrap(m), new long[]{1, 1, S, S})) {
            Map<String, OnnxTensor> feeds = new HashMap<>();
            feeds.put("image", ti); feeds.put("mask", tm);
            if (gen != fillGen) return null;
            try (OrtSession.Result r = s.run(feeds, ro)) {
                FloatBuffer fb = ((OnnxTensor) r.get(0)).getFloatBuffer();
                float[] o = new float[fb.remaining()]; fb.get(o);
                float mx = 0; for (int i = 0; i < o.length; i += 97) mx = Math.max(mx, o[i]);
                float scale = mx <= 2f ? 255f : 1f;
                byte[] out = new byte[3 * n];
                for (int i = 0; i < n; i++) for (int c = 0; c < 3; c++) {
                    int v = Math.round(o[i + c * n] * scale);
                    out[i * 3 + c] = (byte) Math.max(0, Math.min(255, v));
                }
                return out;
            }
        } catch (Exception e) {
            if (gen != fillGen) return null;   // terminated on purpose
            throw e;
        } finally {
            fillRun = null;
            try { ro.close(); } catch (Exception ignored) { }
        }
    }

    /** IEEE 754 half from float (round to nearest). */
    static short toHalf(float f) {
        int x = Float.floatToIntBits(f);
        int sign = (x >>> 16) & 0x8000;
        int val = (x & 0x7fffffff) + 0x1000;
        if (val >= 0x47800000) {
            if ((x & 0x7fffffff) >= 0x47800000) {
                if (val < 0x7f800000) return (short) (sign | 0x7c00);
                return (short) (sign | 0x7c00 | ((x & 0x007fffff) >>> 13));
            }
            return (short) (sign | 0x7bff);
        }
        if (val >= 0x38800000) return (short) (sign | ((val - 0x38000000) >>> 13));
        if (val < 0x33000000) return (short) sign;
        val = (x & 0x7fffffff) >>> 23;
        return (short) (sign | ((((x & 0x7fffff) | 0x800000) + (0x800000 >>> (val - 102))) >>> (126 - val)));
    }
}
