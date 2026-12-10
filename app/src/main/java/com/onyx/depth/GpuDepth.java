package com.onyx.depth;

import android.util.Log;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.gpu.GpuDelegate;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Depth on the phone's GPU (LiteRT GPU delegate, 16-bit maths). Android restricts which CPU cores
 * a background app may use, but not the GPU — so background video conversion runs at full speed.
 * Fixed 336×336 input (frames are squashed to square; depth is stretched back when shown).
 * Must be created and used on the same thread.
 */
final class GpuDepth implements AutoCloseable {
    static final String MODEL = "depth_anything_v2_small_336.tflite";
    static final int S = 336;
    private static final String TAG = "OnyxDepth";

    private final GpuDelegate gpu;
    private final Interpreter it;
    private final ByteBuffer in, out;

    final boolean fp16;

    /**
     * Full 32-bit GPU maths (verified correct on Pixel 6 Pro; 16-bit overflowed in testing).
     * Compiled GPU programs are cached, so only the first run pays the setup cost.
     */
    static GpuDepth open(android.content.Context c, File model) throws Exception {
        File cache = new File(c.getCacheDir(), "gpu-kernels"); cache.mkdirs();
        return new GpuDepth(model, false, cache);
    }

    GpuDepth(File model, boolean fp16, File cacheDir) throws Exception {
        this.fp16 = fp16;
        GpuDelegate.Options go = new GpuDelegate.Options();
        go.setPrecisionLossAllowed(fp16);
        if (cacheDir != null) go.setSerializationParams(cacheDir.getAbsolutePath(), "da2_" + model.length() + (fp16 ? "_h" : "_f"));
        go.setInferencePreference(GpuDelegate.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED);
        gpu = new GpuDelegate(go);
        Interpreter.Options o = new Interpreter.Options();
        o.addDelegate(gpu);
        MappedByteBuffer mb;
        try (FileInputStream fi = new FileInputStream(model); FileChannel ch = fi.getChannel()) {
            mb = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
        }
        long t0 = System.currentTimeMillis();
        it = new Interpreter(mb, o);
        in = ByteBuffer.allocateDirect(S * S * 3 * 4).order(ByteOrder.nativeOrder());
        out = ByteBuffer.allocateDirect(S * S * 4).order(ByteOrder.nativeOrder());
        // Warm-up + sanity check: the GPU must produce a real (non-flat, finite) depth map.
        float[] probe = new float[3 * S * S];
        for (int i = 0; i < probe.length; i++) probe[i] = (float) Math.sin(i * 0.013) * 1.5f;
        float[] d = run(probe);
        float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
        boolean bad = false;
        for (float v : d) { if (Float.isNaN(v) || Float.isInfinite(v)) { bad = true; break; } mn = Math.min(mn, v); mx = Math.max(mx, v); }
        if (bad || !(mx - mn > 1e-4f)) { close(); throw new Exception(bad ? "invalid values" : "flat result"); }
        Log.i(TAG, "GPU depth ready (" + (fp16 ? "fp16" : "fp32") + ") in " + (System.currentTimeMillis() - t0) + " ms");
    }

    /** Normalised CHW (3×S×S) in → depth S×S out (near = bigger). */
    float[] run(float[] chw) {
        final int n = S * S;
        in.rewind();
        FloatBuffer fb = in.asFloatBuffer();
        for (int i = 0; i < n; i++) { fb.put(chw[i]); fb.put(chw[i + n]); fb.put(chw[i + 2 * n]); }   // CHW → NHWC
        out.rewind();
        it.run(in, out);
        out.rewind();
        float[] r = new float[n];
        out.asFloatBuffer().get(r);
        return r;
    }

    @Override public void close() {
        try { it.close(); } catch (Exception ignored) { }
        try { gpu.close(); } catch (Exception ignored) { }
    }
}
