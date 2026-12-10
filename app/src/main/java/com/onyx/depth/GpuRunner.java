package com.onyx.depth;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Runs the GPU depth engine on its own thread (GPU delegates must stay on the thread that made
 * them) and puts time limits on it, so a stuck GPU driver can never hang a conversion: the caller
 * gets an exception and falls back to the CPU.
 */
final class GpuRunner implements AutoCloseable {
    private final ExecutorService ex = Executors.newSingleThreadExecutor(r -> new Thread(r, "onyx-gpu"));
    private GpuDepth g;

    static GpuRunner start(Context c, File model, long setupTimeoutMs) throws Exception {
        GpuRunner r = new GpuRunner();
        Future<GpuDepth> f = r.ex.submit(() -> GpuDepth.open(c, model));
        try { r.g = f.get(setupTimeoutMs, TimeUnit.MILLISECONDS); }
        catch (Exception e) { f.cancel(true); r.ex.shutdownNow(); throw new Exception("GPU setup failed or timed out", e); }
        return r;
    }

    float[] run(float[] chw) throws Exception {
        Future<float[]> f = ex.submit(() -> g.run(chw));
        try { return f.get(20, TimeUnit.SECONDS); }
        catch (Exception e) { f.cancel(true); throw new Exception("GPU frame failed or timed out", e); }
    }

    @Override public void close() {
        try { ex.submit(() -> { if (g != null) g.close(); }).get(10, TimeUnit.SECONDS); } catch (Exception e) { Log.w("OnyxDepth", "gpu close", e); }
        ex.shutdownNow();
    }
}
