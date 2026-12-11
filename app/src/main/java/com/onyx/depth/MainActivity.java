package com.onyx.depth;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * Native shell for Onyx Depth. The 3D engine (WebGL + on-device AI) lives in assets/www and is
 * served from a private https origin so camera access, WebAssembly threads and caching all work.
 */
public class MainActivity extends Activity {
    private static final String TAG = "OnyxDepth";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/index.html";
    private static final int REQ_CAMERA = 11;
    private static final int REQ_PICK = 12;
    private static final int REQ_VIDEO = 13;
    private static final int REQ_NOTIF = 14;

    private static WeakReference<MainActivity> current = new WeakReference<>(null);
    private final Map<String, String[]> pendingSaves = new java.util.concurrent.ConcurrentHashMap<>();
    private String pendingQuality = "balanced";
    private String launchVideo;

    private WebView web;
    private PermissionRequest pendingPermission;
    private ValueCallback<Uri[]> pendingFiles;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        setContentView(web);
        hideSystemBars();
        requestHighRefreshRate();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        web.addJavascriptInterface(new Bridge(), "OnyxNative");
        web.setWebViewClient(new AssetServer());
        web.setWebChromeClient(new Chrome());
        current = new WeakReference<>(this);
        launchVideo = getIntent() != null ? getIntent().getStringExtra("openVideo") : null;
        clearAiDir();
        web.loadUrl(HOME);
        // A conversion was interrupted (phone restarted, app killed): pick it up again.
        if (DepthService.prefs(this).getString("job", null) != null && DepthService.status == null) {
            try { startForegroundService(new Intent(this, DepthService.class).setAction(DepthService.ACTION_START)); } catch (Exception e) { Log.w(TAG, "resume", e); }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String id = intent.getStringExtra("openVideo");
        if (id != null) js("window.onyxNative && window.onyxNative(" + quote("{\"type\":\"open\",\"id\":" + JSONObject.quote(id) + "}") + ")");
    }

    /** Send an event to the page (from any thread). */
    static void sendEvent(JSONObject ev) {
        MainActivity a = current.get();
        if (a != null) a.js("window.onyxNative && window.onyxNative(" + quote(ev.toString()) + ")");
    }

    void js(String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private static String quote(String s) { return JSONObject.quote(s); }

    private File aiDir() { File d = new File(getCacheDir(), "ai"); d.mkdirs(); return d; }
    private void clearAiDir() { File[] fs = aiDir().listFiles(); if (fs != null) for (File f : fs) f.delete(); }

    private static void writeBytes(File f, byte[] b) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); }
        if (!tmp.renameTo(f)) throw new IOException("rename");
    }

    /** Ask for the display's fastest mode (120 Hz on Pixel 6 Pro): smoother motion = stronger 3D illusion. */
    private void requestHighRefreshRate() {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            Display.Mode cur = d.getMode(), best = cur;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) best = m;
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
        } catch (Exception e) {
            Log.w(TAG, "refresh rate", e);
        }
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    protected void onResume() { super.onResume(); if (web != null) web.onResume(); }

    @Override
    protected void onPause() { if (web != null) web.onPause(); super.onPause(); }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) AiEngine.get(this).releaseFill();
    }

    @Override
    protected void onDestroy() { if (web != null) web.destroy(); super.onDestroy(); }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("window.onyxBack ? window.onyxBack() : false", value -> {
            if (!"true".equals(value)) finish();
        });
    }

    // ---- Physical screen size, so the 3D window matches the real glass --------------------------

    private class Bridge {
        @JavascriptInterface public boolean hasNativeAI() { return true; }
        @JavascriptInterface public int aiThreads() { return AiEngine.threads(); }
        /** Benchmark thread counts on this phone; returns JSON {threads: ms}. Runs synchronously. */
        @JavascriptInterface public String aiBench(String threadList, int w, int h, int runs) {
            JSONObject o = new JSONObject();
            for (String t : threadList.split(",")) {
                try { o.put(t, AiEngine.get(MainActivity.this).bench(Integer.parseInt(t.trim()), w, h, runs)); }
                catch (Exception e) { try { o.put(t, "err " + e.getMessage()); } catch (Exception ignored) { } }
            }
            return o.toString();
        }
        /** Benchmark the GPU depth engine: JSON {initMs, medianMs} or {error}. */
        @JavascriptInterface public String aiBenchGpu(int runs, boolean fp16) {
            JSONObject o = new JSONObject();
            try {
                long t0 = System.currentTimeMillis();
                File kc = new File(getCacheDir(), "gpu-kernels"); kc.mkdirs();
                try (GpuDepth g = new GpuDepth(AiEngine.get(MainActivity.this).model(GpuDepth.MODEL), fp16, kc)) {
                    o.put("precision", fp16 ? "fp16" : "fp32");
                    o.put("initMs", System.currentTimeMillis() - t0);
                    float[] in = new float[3 * GpuDepth.S * GpuDepth.S];
                    long[] t = new long[runs];
                    for (int r = 0; r < runs; r++) { long a = System.nanoTime(); g.run(in); t[r] = (System.nanoTime() - a) / 1_000_000; }
                    java.util.Arrays.sort(t); o.put("medianMs", t[runs / 2]);
                }
            } catch (Throwable e) { try { o.put("error", String.valueOf(e)); } catch (Exception ignored) { } }
            return o.toString();
        }
        @JavascriptInterface public void aiSetThreads(int n) { AiEngine.get(MainActivity.this).setThreads(n); }

        /** Depth for an RGB image (base64, w×h×3). Result → /ai/ID.bin (float32), then __nativeAI(id, info). */
        @JavascriptInterface
        public void aiDepth(String id, String b64, int w, int h) {
            final byte[] rgb = Base64.decode(b64, Base64.DEFAULT);
            AiEngine ai = AiEngine.get(MainActivity.this);
            ai.depthExec.submit(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    int[] d = new int[2];
                    float[] o = ai.depth(AiEngine.rgbToChw(rgb, w, h), w, h, d, null);
                    ByteBuffer bb = ByteBuffer.allocate(o.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                    bb.asFloatBuffer().put(o);
                    writeBytes(new File(aiDir(), id + ".bin"), bb.array());
                    aiReply(id, new JSONObject().put("ok", true).put("w", d[0]).put("h", d[1]).put("ms", System.currentTimeMillis() - t0));
                } catch (Throwable e) { aiFail(id, e); }
            });
        }

        /** LaMa fill: 512×512 RGB + mask (base64). Result → /ai/ID.bin (RGB bytes). Cancelled by aiCancelFill. */
        @JavascriptInterface
        public void aiFill(String id, String rgbB64, String maskB64) {
            final byte[] rgb = Base64.decode(rgbB64, Base64.DEFAULT), mask = Base64.decode(maskB64, Base64.DEFAULT);
            AiEngine ai = AiEngine.get(MainActivity.this);
            final int gen = ai.fillGeneration();
            ai.fillExec.submit(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    byte[] out = ai.fill(rgb, mask, gen);
                    if (out == null) { aiReply(id, new JSONObject().put("ok", false).put("cancelled", true)); return; }
                    writeBytes(new File(aiDir(), id + ".bin"), out);
                    aiReply(id, new JSONObject().put("ok", true).put("ms", System.currentTimeMillis() - t0));
                } catch (Throwable e) { aiFail(id, e); }
            });
        }

        /** Subject matte (MODNet) for RGB w×h. Result → /ai/ID.bin (float32 alpha). */
        @JavascriptInterface
        public void aiMatte(String id, String b64, int w, int h) {
            final byte[] rgb = Base64.decode(b64, Base64.DEFAULT);
            AiEngine ai = AiEngine.get(MainActivity.this);
            ai.depthExec.submit(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    float[] o = ai.matte(rgb, w, h);
                    ByteBuffer bb = ByteBuffer.allocate(o.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                    bb.asFloatBuffer().put(o);
                    writeBytes(new File(aiDir(), id + ".bin"), bb.array());
                    aiReply(id, new JSONObject().put("ok", true).put("w", w).put("h", h).put("ms", System.currentTimeMillis() - t0));
                } catch (Throwable e) { aiFail(id, e); }
            });
        }

        // ---- Save exports (MP4 / GIF) to the phone's gallery, streamed in base64 chunks ----
        @JavascriptInterface public String saveBegin(String name, String mime) {
            try {
                String id = "s" + System.nanoTime();
                File f = new File(getCacheDir(), id + ".part"); f.delete();
                pendingSaves.put(id, new String[]{name, mime, f.getPath()});
                return id;
            } catch (Exception e) { return ""; }
        }
        @JavascriptInterface public boolean saveAppend(String id, String b64) {
            String[] s = pendingSaves.get(id); if (s == null) return false;
            try (FileOutputStream o = new FileOutputStream(s[2], true)) { o.write(Base64.decode(b64, Base64.DEFAULT)); return true; }
            catch (Exception e) { Log.e(TAG, "save append", e); return false; }
        }
        @JavascriptInterface public String saveFinish(String id) {
            String[] s = pendingSaves.remove(id); if (s == null) return "error: unknown save";
            File f = new File(s[2]);
            try { return saveToGallery(f, s[0], s[1]); }
            catch (Exception e) { Log.e(TAG, "save", e); return "error: " + e.getMessage(); }
            finally { f.delete(); }
        }

        @JavascriptInterface public void aiCancelFill() { AiEngine.get(MainActivity.this).cancelFill(); }
        @JavascriptInterface public void aiFree(String id) { new File(aiDir(), id + ".bin").delete(); }

        /** Open the system video picker; conversion then runs in the background service. */
        @JavascriptInterface
        public void pickVideo(String quality) {
            pendingQuality = quality == null ? "balanced" : quality;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("video/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(i, REQ_VIDEO); } catch (Exception e) { Log.w(TAG, "picker", e); }
            });
        }

        @JavascriptInterface public void cancelVideo() {
            DepthService.requestCancel(MainActivity.this);
            startService(new Intent(MainActivity.this, DepthService.class).setAction(DepthService.ACTION_CANCEL));
        }
        @JavascriptInterface public String videoStatus() { JSONObject s = DepthService.status; return s == null ? "null" : s.toString(); }
        @JavascriptInterface public String listVideos() { return DepthService.list(MainActivity.this).toString(); }
        @JavascriptInterface public String videoMeta(String id) { JSONObject m = DepthService.meta(MainActivity.this, id); return m == null ? "null" : m.toString(); }
        @JavascriptInterface public String takeLaunchVideo() { String v = launchVideo; launchVideo = null; return v; }
        @JavascriptInterface public void deleteVideo(String id) {
            for (String ext : new String[]{".odv", ".json", ".raw"}) new File(DepthService.dir(MainActivity.this), id + ext).delete();
        }

        @JavascriptInterface
        public String screenInfo() {
            DisplayMetrics m = new DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(m);
            return "{\"xdpi\":" + m.xdpi + ",\"ydpi\":" + m.ydpi + ",\"widthPx\":" + m.widthPixels
                    + ",\"heightPx\":" + m.heightPixels + ",\"density\":" + m.density + "}";
        }
    }

    // ---- Serves assets/www over https://appassets.androidplatform.net/ ----------------------------

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html"); MIME.put("js", "text/javascript"); MIME.put("mjs", "text/javascript");
        MIME.put("css", "text/css"); MIME.put("wasm", "application/wasm"); MIME.put("json", "application/json");
        MIME.put("png", "image/png"); MIME.put("jpg", "image/jpeg"); MIME.put("jpeg", "image/jpeg");
        MIME.put("svg", "image/svg+xml"); MIME.put("mp4", "video/mp4"); MIME.put("onnx", "application/octet-stream"); MIME.put("task", "application/octet-stream");
    }

    private void aiReply(String id, JSONObject info) {
        js("window.__nativeAI && window.__nativeAI(" + quote(id) + "," + info.toString() + ")");
    }
    private void aiFail(String id, Throwable e) {
        Log.e(TAG, "AI job failed", e);
        try { aiReply(id, new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage()))); } catch (Exception ignored) { }
    }

    /** Stream a file or content URI with HTTP Range support (needed for video seeking). */
    private WebResourceResponse ranged(WebResourceRequest req, String mime, InputStreamOpener opener, long length) throws IOException {
        Map<String, String> h = new HashMap<>();
        h.put("Accept-Ranges", "bytes");
        h.put("Cross-Origin-Resource-Policy", "same-origin");
        h.put("Cache-Control", "no-store");
        long start = 0, end = length - 1;
        String range = req.getRequestHeaders() != null ? req.getRequestHeaders().get("Range") : null;
        if (range == null && req.getRequestHeaders() != null) range = req.getRequestHeaders().get("range");
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String[] p = range.substring(6).split("-", 2);
            try {
                if (!p[0].isEmpty()) start = Long.parseLong(p[0].trim());
                if (p.length > 1 && !p[1].trim().isEmpty()) end = Math.min(end, Long.parseLong(p[1].trim()));
                else if (p[0].isEmpty() && p.length > 1) { start = Math.max(0, length - Long.parseLong(p[1].trim())); }
                partial = true;
            } catch (NumberFormatException ignored) { }
        }
        if (start > end) start = end;
        // WebView applies the Range itself by skipping into the stream we return, so hand it the
        // stream from byte 0 (skips are cheap file seeks) and only cap where it must stop.
        final long limit = end + 1;
        InputStream in = opener.open(0);
        InputStream limited = new FilterInputStream(in) {
            long left = limit;
            @Override public int read() throws IOException { if (left <= 0) return -1; int b = super.read(); if (b >= 0) left--; return b; }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) return -1; int r = super.read(b, off, (int) Math.min(len, left)); if (r > 0) left -= r; return r;
            }
            @Override public long skip(long n) throws IOException { long k = super.skip(Math.min(n, left)); if (k > 0) left -= k; return k; }
        };
        // (No Content-Length: WebView adds its own, and a duplicate breaks the video player.)
        if (partial) h.put("Content-Range", "bytes " + start + "-" + end + "/" + length);
        return new WebResourceResponse(mime, null, partial ? 206 : 200, partial ? "Partial Content" : "OK", h, limited);
    }

    private interface InputStreamOpener { InputStream open(long start) throws IOException; }

    private WebResourceResponse serveMedia(WebResourceRequest req, String path) {
        try {
            if (path.startsWith("/ai/")) {
                File f = new File(aiDir(), path.substring(4));
                if (!f.getCanonicalPath().startsWith(aiDir().getCanonicalPath()) || !f.exists()) return null;
                return ranged(req, "application/octet-stream", s -> { FileInputStream fi = new FileInputStream(f); fi.getChannel().position(s); return fi; }, f.length());
            }
            if (path.startsWith("/media/depth/")) {
                String id = path.substring(13).replaceAll("[^A-Za-z0-9_-]", "");
                File f = new File(DepthService.dir(this), id + ".odv");
                if (!f.exists()) return null;
                return ranged(req, "application/octet-stream", s -> { FileInputStream fi = new FileInputStream(f); fi.getChannel().position(s); return fi; }, f.length());
            }
            if (path.startsWith("/media/video/")) {
                String id = path.substring(13).replaceAll("[^A-Za-z0-9_-]", "");
                JSONObject m = DepthService.meta(this, id);
                if (m == null) return null;
                Uri uri = Uri.parse(m.getString("uri"));
                ContentResolver cr = getContentResolver();
                long len;
                try (android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r")) { len = pfd.getStatSize(); }
                String mime = cr.getType(uri); if (mime == null) mime = "video/mp4";
                // Plain file stream on the descriptor: its channel position really moves (the asset-fd
                // stream on newer Android reads from its own offset and ignores seeks).
                return ranged(req, mime, s -> {
                    android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
                    FileInputStream fi = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
                    fi.getChannel().position(s);
                    return fi;
                }, len);
            }
        } catch (Exception e) { Log.w(TAG, "media " + path, e); }
        return null;
    }

    private class AssetServer extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (!HOST.equals(u.getHost())) return null;
            String path = u.getPath();
            if (path != null && (path.startsWith("/ai/") || path.startsWith("/media/"))) {
                WebResourceResponse r = serveMedia(request, path);
                return r != null ? r : notFound();
            }
            if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
            if (path.contains("..")) return notFound();
            String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase();
            String mime = MIME.containsKey(ext) ? MIME.get(ext) : "application/octet-stream";
            try {
                InputStream in = getAssets().open("www" + path);
                Map<String, String> h = new HashMap<>();
                // Cross-origin isolation lets the depth AI use several CPU threads.
                h.put("Cross-Origin-Opener-Policy", "same-origin");
                h.put("Cross-Origin-Embedder-Policy", "require-corp");
                h.put("Cross-Origin-Resource-Policy", "same-origin");
                h.put("Cache-Control", "no-cache");
                String enc = mime.startsWith("text/") || mime.equals("application/json") ? "utf-8" : null;
                return new WebResourceResponse(mime, enc, 200, "OK", h, in);
            } catch (IOException e) {
                return notFound();
            }
        }

        private WebResourceResponse notFound() {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), null);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (HOST.equals(u.getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
            return true;
        }
    }

    // ---- Camera permission + photo picker -------------------------------------------------------

    private class Chrome extends WebChromeClient {
        @Override
        public void onPermissionRequest(PermissionRequest request) {
            runOnUiThread(() -> {
                boolean wantsCamera = false;
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
                }
                if (!wantsCamera) { request.deny(); return; }
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    pendingPermission = request;
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                }
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (pendingFiles != null) pendingFiles.onReceiveValue(null);
            pendingFiles = callback;
            boolean video = false;
            String[] types = params.getAcceptTypes();
            if (types != null) for (String t : types) if (t != null && t.startsWith("video")) video = true;
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(video ? "video/*" : "image/*");
            try {
                startActivityForResult(Intent.createChooser(i, video ? "Choose a video" : "Choose a photo"), REQ_PICK);
            } catch (Exception e) {
                pendingFiles = null;
                callback.onReceiveValue(null);
                return false;
            }
            return true;
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            Log.d(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            return true;
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_CAMERA || pendingPermission == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            pendingPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            pendingPermission.deny();
        }
        pendingPermission = null;
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_VIDEO) { onVideoPicked(result, data); return; }
        if (code != REQ_PICK || pendingFiles == null) return;
        Uri[] uris = null;
        if (result == RESULT_OK && data != null && data.getData() != null) uris = new Uri[]{data.getData()};
        pendingFiles.onReceiveValue(uris);
        pendingFiles = null;
    }

    private void onVideoPicked(int result, Intent data) {
        if (result != RESULT_OK || data == null || data.getData() == null) {
            sendEvent(jsonOf("type", "pickCancelled")); return;
        }
        Uri uri = data.getData();
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception e) { Log.w(TAG, "persist", e); }
        String name = displayName(uri);
        String id = hash(uri.toString() + "|" + pendingQuality);
        if (DepthService.meta(this, id) != null && new File(DepthService.dir(this), id + ".odv").exists()) {
            sendEvent(jsonOf("type", "open", "id", id)); return;   // already converted
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        DepthService.start(this, id, uri, name, pendingQuality);
        sendEvent(jsonOf("type", "queued", "id", id, "name", name));
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "video";
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder(); for (int i = 0; i < 8; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (Exception e) { return Long.toHexString(s.hashCode() & 0xffffffffL); }
    }

    private static JSONObject jsonOf(String... kv) {
        JSONObject o = new JSONObject();
        try { for (int i = 0; i + 1 < kv.length; i += 2) o.put(kv[i], kv[i + 1]); } catch (Exception ignored) { }
        return o;
    }

    /** Copy a finished export into the gallery (Movies/ or Pictures/ "Onyx Depth"). */
    private String saveToGallery(File f, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new Exception("needs Android 10+");
        boolean video = mime.startsWith("video/");
        android.content.ContentValues cv = new android.content.ContentValues();
        cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, (video ? "Movies" : "Pictures") + "/Onyx Depth");
        cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        Uri coll = video ? android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                         : android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = getContentResolver().insert(coll, cv);
        if (uri == null) throw new Exception("gallery insert failed");
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri); FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16]; int k; while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
        }
        cv.clear(); cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, cv, null, null);
        return "ok:" + (video ? "Movies" : "Pictures") + "/Onyx Depth/" + name;
    }
}
