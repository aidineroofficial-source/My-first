package com.onyx.depth;

import android.content.Context;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.nio.ByteBuffer;

/**
 * Fast frame source: hardware-decodes the video once, in order (MediaCodec), and hands out the
 * frames closest to the requested times, already scaled/rotated into the model's CHW input.
 * Much faster than MediaMetadataRetriever, which re-decodes from the last keyframe for every frame.
 */
final class FrameSource implements AutoCloseable {
    interface Sink { void frame(int index, float[] chw) throws Exception; }
    interface Cancel { boolean cancelled(); }

    private static final float[] MEAN = {0.485f, 0.456f, 0.406f}, STD = {0.229f, 0.224f, 0.225f};
    private final MediaExtractor ex = new MediaExtractor();
    private MediaCodec codec;
    private final int rotation;

    FrameSource(Context c, Uri uri, int rotation) throws Exception {
        this.rotation = ((rotation % 360) + 360) % 360;
        ex.setDataSource(c, uri, null);
        int track = -1; MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("video/")) { track = i; fmt = f; break; }
        }
        if (track < 0) throw new Exception("no video track");
        ex.selectTrack(track);
        codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        codec.configure(fmt, null, null, 0);
        codec.start();
    }

    /**
     * Produce frames for targetsUs[from..] (ascending). mw×mh is the model size in display
     * orientation. Calls sink(i, chw) for every target index in order.
     */
    void run(long[] targetsUs, int from, int mw, int mh, Sink sink, Cancel cancel) throws Exception {
        if (from >= targetsUs.length) return;
        ex.seekTo(targetsUs[from], MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        int next = from;
        float[] last = null;
        long idleSince = System.currentTimeMillis();
        while (next < targetsUs.length) {
            if (cancel.cancelled()) return;
            if (!inputDone) {
                int ii = codec.dequeueInputBuffer(5000);
                if (ii >= 0) {
                    ByteBuffer buf = codec.getInputBuffer(ii);
                    int size = ex.readSampleData(buf, 0);
                    if (size < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true; }
                    else { codec.queueInputBuffer(ii, 0, size, ex.getSampleTime(), 0); ex.advance(); }
                }
            }
            int oi = codec.dequeueOutputBuffer(info, 5000);
            if (oi >= 0) {
                idleSince = System.currentTimeMillis();
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long pts = info.presentationTimeUs;
                // Is this frame needed for one or more targets? (target ≤ pts + half a keyframe gap)
                if (info.size > 0 && next < targetsUs.length && pts + 20_000 >= targetsUs[next]) {
                    Image img = codec.getOutputImage(oi);
                    if (img == null) { codec.releaseOutputBuffer(oi, false); throw new Exception("decoder gives no image"); }
                    float[] chw = toChw(img, mw, mh);
                    img.close();
                    while (next < targetsUs.length && pts + 20_000 >= targetsUs[next]) { sink.frame(next, next + 1 < targetsUs.length && pts + 20_000 >= targetsUs[next + 1] ? chw.clone() : chw); next++; }
                    last = chw;
                }
                codec.releaseOutputBuffer(oi, false);
                if (eos) break;
            } else if (System.currentTimeMillis() - idleSince > 10_000) {
                throw new Exception("video decoder stalled");
            }
        }
        // Video ended early: repeat the last frame for any remaining targets.
        while (next < targetsUs.length && last != null) { sink.frame(next, last.clone()); next++; }
        if (next < targetsUs.length) throw new Exception("could not decode the video");
    }

    /** YUV image → normalised CHW at mw×mh (display orientation), with simple area averaging. */
    private float[] toChw(Image img, int mw, int mh) {
        Rect cr = img.getCropRect();
        int sw = cr.width(), sh = cr.height(), ox = cr.left, oy = cr.top;
        Image.Plane[] p = img.getPlanes();
        ByteBuffer Y = p[0].getBuffer(), U = p[1].getBuffer(), V = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uRow = p[1].getRowStride(), uPix = p[1].getPixelStride();
        int vRow = p[2].getRowStride(), vPix = p[2].getPixelStride();
        boolean swap = rotation == 90 || rotation == 270;
        int dw = swap ? sh : sw, dh = swap ? sw : sh;   // display size
        int n = mw * mh; float[] out = new float[3 * n];
        float sx = dw / (float) mw, sy = dh / (float) mh;
        int taps = Math.max(1, Math.min(3, (int) Math.min(sx, sy)));   // 1..3 samples per axis
        for (int ty = 0; ty < mh; ty++) {
            for (int tx = 0; tx < mw; tx++) {
                float r = 0, g = 0, b = 0;
                for (int jy = 0; jy < taps; jy++) for (int jx = 0; jx < taps; jx++) {
                    int dx = Math.min(dw - 1, (int) ((tx + (jx + 0.5f) / taps) * sx));
                    int dy = Math.min(dh - 1, (int) ((ty + (jy + 0.5f) / taps) * sy));
                    int px, py;   // source pixel for this display pixel
                    switch (rotation) {
                        case 90: px = dy; py = sh - 1 - dx; break;
                        case 180: px = sw - 1 - dx; py = sh - 1 - dy; break;
                        case 270: px = sw - 1 - dy; py = dx; break;
                        default: px = dx; py = dy;
                    }
                    px += ox; py += oy;
                    float yy = (Y.get(py * yRow + px * yPix) & 0xFF) - 16f;
                    int cx = px >> 1, cy = py >> 1;
                    float uu = (U.get(cy * uRow + cx * uPix) & 0xFF) - 128f;
                    float vv = (V.get(cy * vRow + cx * vPix) & 0xFF) - 128f;
                    float c = 1.164f * yy;
                    r += c + 1.596f * vv; g += c - 0.392f * uu - 0.813f * vv; b += c + 2.017f * uu;
                }
                float k = 1f / (taps * taps * 255f);
                int i = ty * mw + tx;
                out[i] = (clamp(r * k) - MEAN[0]) / STD[0];
                out[i + n] = (clamp(g * k) - MEAN[1]) / STD[1];
                out[i + 2 * n] = (clamp(b * k) - MEAN[2]) / STD[2];
            }
        }
        return out;
    }

    private static float clamp(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    @Override public void close() {
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) { }
        try { ex.release(); } catch (Exception ignored) { }
    }
}
