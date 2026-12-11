// On-device AI: Depth Anything V2 Small (depth) + LaMa (fills in what's hidden behind the subject),
// plus the image processing that turns one photo into two 3D layers.

import { ai } from './ai.js';

// ---- Native AI (Android app): multi-core ONNX Runtime through the OnyxNative bridge ----
export const NATIVE = (() => { try { return !!(window.OnyxNative && window.OnyxNative.hasNativeAI()); } catch { return false; } })();
const waiters = new Map(); let nseq = 0;
window.__nativeAI = (id, info) => { const w = waiters.get(id); if (w) { waiters.delete(id); w(info); } };
function callNative(start) {
  const id = 'j' + (++nseq) + '_' + Date.now().toString(36);
  return new Promise((res) => { waiters.set(id, (info) => res({ id, info })); start(id); });
}
function b64(bytes) {
  let s = ''; for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
  return btoa(s);
}
async function takeResult(id) {
  const buf = await (await fetch('./ai/' + id + '.bin')).arrayBuffer();
  try { window.OnyxNative.aiFree(id); } catch {}
  return buf;
}
function rgbBytes(px, n) { const o = new Uint8Array(n * 3); for (let i = 0; i < n; i++) { o[i * 3] = px[i * 4]; o[i * 3 + 1] = px[i * 4 + 1]; o[i * 3 + 2] = px[i * 4 + 2]; } return o; }
export function cancelFill() { if (NATIVE) { try { window.OnyxNative.aiCancelFill(); } catch {} } }

const DEPTH_URL = './models/depth_anything_v2_small_q8.onnx';
const LAMA_URL = './models/lama_inpaint.onnx';
const LSIZE = 512;
const MEAN = [0.485, 0.456, 0.406], STD = [0.229, 0.224, 0.225];

// Model input size: long side `long`, short side scaled to keep the photo's shape (multiples of 14).
export function depthSize(w, h, long) {
  const r = Math.min(w, h) / Math.max(w, h), s = Math.max(14, Math.round(long * r / 14) * 14);
  return w >= h ? [long, s] : [s, long];
}

export class DepthEstimator {
  // Runs in the background worker. Returns { data: Float32Array (near = bigger), w, h }.
  async estimate(source, onStatus = () => {}, long = 518) {
    if (NATIVE) {
      onStatus('Measuring depth…');
      const sw = source.videoWidth || source.width, sh = source.videoHeight || source.height;
      const [w, h] = depthSize(sw, sh, long);
      const px = pixels(source, w, h);
      const { id, info } = await callNative((id) => window.OnyxNative.aiDepth(id, b64(rgbBytes(px, w * h)), w, h));
      if (!info.ok) throw new Error(info.error || 'depth failed');
      this.lastMs = info.ms;
      return { data: new Float32Array(await takeResult(id)), w: info.w, h: info.h };
    }
    onStatus('Loading depth AI…');
    const info = await ai.load('depth', DEPTH_URL);
    onStatus('Measuring depth…');
    const sw = source.videoWidth || source.width, sh = source.videoHeight || source.height;
    const [w, h] = depthSize(sw, sh, long);
    const px = pixels(source, w, h), n = w * h, input = new Float32Array(3 * n);
    for (let i = 0; i < n; i++) for (let c = 0; c < 3; c++) input[i + c * n] = (px[i * 4 + c] / 255 - MEAN[c]) / STD[c];
    const res = await ai.run('depth', { [info.inputNames[0]]: { data: input, dims: [1, 3, h, w] } });
    const o = res.outputs[info.outputNames[0]], d = o.dims;
    this.lastMs = res.ms;
    return { data: o.data instanceof Float32Array ? o.data : Float32Array.from(o.data), w: d[d.length - 1], h: d[d.length - 2] };
  }
}

function maskTo512(mask, mw, mh) {
  const m = new Uint8Array(LSIZE * LSIZE);
  for (let y = 0; y < LSIZE; y++) {
    const sy = Math.min(mh - 1, Math.floor((y + 0.5) * mh / LSIZE));
    for (let x = 0; x < LSIZE; x++) m[y * LSIZE + x] = mask[sy * mw + Math.min(mw - 1, Math.floor((x + 0.5) * mw / LSIZE))] ? 1 : 0;
  }
  return m;
}

export class Inpainter {
  async fillNative(source, mask, mw, mh) {
    const n = LSIZE * LSIZE, px = pixels(source, LSIZE, LSIZE);
    const { id, info } = await callNative((id) => window.OnyxNative.aiFill(id, b64(rgbBytes(px, n)), b64(maskTo512(mask, mw, mh))));
    if (!info.ok) throw new Error(info.cancelled ? 'cancelled' : (info.error || 'fill failed'));
    this.lastMs = info.ms;
    const rgb = new Uint8Array(await takeResult(id));
    const c = document.createElement('canvas'); c.width = LSIZE; c.height = LSIZE;
    const g = c.getContext('2d'), im = g.createImageData(LSIZE, LSIZE);
    for (let i = 0; i < n; i++) { im.data[i * 4] = rgb[i * 3]; im.data[i * 4 + 1] = rgb[i * 3 + 1]; im.data[i * 4 + 2] = rgb[i * 3 + 2]; im.data[i * 4 + 3] = 255; }
    g.putImageData(im, 0, 0);
    return c;
  }

  // source: canvas; mask: Uint8Array (1 = fill) at mw×mh. Returns a 512×512 canvas with the holes filled.
  async fill(source, mask, mw, mh) {
    if (NATIVE) return this.fillNative(source, mask, mw, mh);
    const info = await ai.load('lama', LAMA_URL);
    const px = pixels(source, LSIZE, LSIZE), n = LSIZE * LSIZE;
    const img = new Float32Array(3 * n), m = new Float32Array(n);
    for (let i = 0; i < n; i++) for (let c = 0; c < 3; c++) img[i + c * n] = px[i * 4 + c] / 255;
    for (let y = 0; y < LSIZE; y++) {
      const sy = Math.min(mh - 1, Math.floor((y + 0.5) * mh / LSIZE));
      for (let x = 0; x < LSIZE; x++) {
        const sx = Math.min(mw - 1, Math.floor((x + 0.5) * mw / LSIZE));
        m[y * LSIZE + x] = mask[sy * mw + sx] ? 1 : 0;
      }
    }
    const res = await ai.run('lama', { image: { data: img, dims: [1, 3, LSIZE, LSIZE] }, mask: { data: m, dims: [1, 1, LSIZE, LSIZE] } });
    this.lastMs = res.ms;
    // Free the fill model's memory between photos (it is big); it reloads in a few seconds.
    ai.release('lama').catch(() => {});
    const o = res.outputs[info.outputNames[0]].data;
    const scale = maxOf(o) <= 2 ? 255 : 1;
    const c = document.createElement('canvas'); c.width = LSIZE; c.height = LSIZE;
    const g = c.getContext('2d'), id = g.createImageData(LSIZE, LSIZE);
    for (let i = 0; i < n; i++) {
      id.data[i * 4] = o[i] * scale; id.data[i * 4 + 1] = o[i + n] * scale; id.data[i * 4 + 2] = o[i + 2 * n] * scale; id.data[i * 4 + 3] = 255;
    }
    g.putImageData(id, 0, 0);
    return c;
  }
}

// ---------- Turning depth into layers ---------------------------------------------------------

// Everything below works on a "work" grid with the photo's aspect ratio (max side WORK).
const WORK = 640;

// Step 1: clean, edge-aligned depth at work resolution (0 = far, 1 = near).
export function prepareDepth(raw, photo) {
  const s = WORK / Math.max(photo.width, photo.height);
  const w = Math.round(photo.width * s), h = Math.round(photo.height * s);
  // Robust normalisation.
  const sorted = Float32Array.from(raw.data).sort(), n0 = sorted.length;
  const lo = sorted[Math.floor(n0 * 0.01)], hi = sorted[Math.floor(n0 * 0.995)], rg = Math.max(1e-6, hi - lo);
  // Bilinear resize from the model's square grid.
  const d = new Float32Array(w * h);
  for (let y = 0; y < h; y++) {
    const fy = Math.max(0, (y + 0.5) * raw.h / h - 0.5), y0 = Math.floor(fy), y1 = Math.min(raw.h - 1, y0 + 1), ty = fy - y0;
    for (let x = 0; x < w; x++) {
      const fx = Math.max(0, (x + 0.5) * raw.w / w - 0.5), x0 = Math.floor(fx), x1 = Math.min(raw.w - 1, x0 + 1), tx = fx - x0;
      const v = (raw.data[y0 * raw.w + x0] * (1 - tx) + raw.data[y0 * raw.w + x1] * tx) * (1 - ty)
              + (raw.data[y1 * raw.w + x0] * (1 - tx) + raw.data[y1 * raw.w + x1] * tx) * ty;
      d[y * w + x] = Math.min(1, Math.max(0, (v - lo) / rg));
    }
  }
  // Snap depth edges to the real edges in the photo (guided filter, photo as guide).
  const gpx = pixels(photo, w, h), I = new Float32Array(w * h);
  for (let i = 0; i < w * h; i++) I[i] = (0.299 * gpx[i * 4] + 0.587 * gpx[i * 4 + 1] + 0.114 * gpx[i * 4 + 2]) / 255;
  const r = Math.max(3, Math.round(w / 90));
  const q = guidedFilter(I, d, w, h, r, 4e-4);
  return { d: q, w, h };
}

// Step 2: split into a foreground "edge" layer and a background layer with the hidden part revealed.
// Returns depth maps + masks (all Float32 0..1 at w×h, top-down rows).
export function buildLayers({ d, w, h }, opts = {}) {
  const tau = opts.tau ?? 0.05;
  const R = Math.max(6, Math.round(Math.max(w, h) * (opts.reach ?? 0.08)));
  // Local background depth: what's behind a nearby edge. Thin near things vanish under a min-filter.
  let B = minFilter(d, w, h, R);
  B = boxBlur(boxBlur(B, w, h, Math.round(R / 3)), w, h, Math.round(R / 3));
  for (let i = 0; i < B.length; i++) B[i] = Math.min(B[i], d[i]);

  // Local foreground depth: the near side of nearby edges.
  let F = maxFilter(d, w, h, R);
  F = boxBlur(boxBlur(F, w, h, Math.round(R / 3)), w, h, Math.round(R / 3));

  const n = w * h, hard = new Uint8Array(n);
  for (let i = 0; i < n; i++) hard[i] = d[i] - B[i] > tau ? 1 : 0;

  // Area to inpaint: the band behind each foreground edge, grown a little to remove colour halos.
  const holeF = maxFilter(Float32Array.from(hard), w, h, 3);
  const hole = new Uint8Array(n); let holeCount = 0;
  for (let i = 0; i < n; i++) { hole[i] = holeF[i] > 0.5 ? 1 : 0; holeCount += hole[i]; }
  const soft = boxBlur(Float32Array.from(holeF), w, h, 2);

  // Foreground alpha: must fully cover the filled area on the inside (so the fill never shows
  // through the subject), but cut sharply at the real outline on the outside. A pixel belongs to
  // the foreground if it is closer to the local foreground depth than to the local background.
  const reach = maxFilter(Float32Array.from(hard), w, h, 8);
  const alpha = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    if (reach[i] < 0.5) continue;
    // Anything in front of its local background stays on the foreground (covers multi-level scenes,
    // e.g. background < body < arm). Only rim pixels next to the outline get the depth test.
    if (hard[i]) { alpha[i] = 1; continue; }
    const mid = (B[i] + F[i]) * 0.5, span = Math.max(0.01, (F[i] - B[i]) * 0.25);
    alpha[i] = smooth(mid - span, mid + span * 0.3, d[i]);
  }
  let fa = boxBlur(alpha, w, h, 1);
  // Fade the inner side gently, well beyond where the fill blends back to the real photo.
  const innerFade = boxBlur(reach, w, h, 3);
  for (let i = 0; i < n; i++) fa[i] *= Math.min(1, innerFade[i] * 1.4);
  // Foreground depth: pushed slightly outward so the cut lands on solid foreground, then smoothed.
  let fgD = boxBlur(maxFilter(d, w, h, 2), w, h, 1);

  // Background depth: local background inside the hole, the real depth elsewhere, blended softly.
  let bgD = new Float32Array(n);
  for (let i = 0; i < n; i++) bgD[i] = d[i] * (1 - soft[i]) + B[i] * soft[i];
  bgD = boxBlur(bgD, w, h, 1);

  return { w, h, fgD, bgD, alpha: fa, hole, holeSoft: soft, holeRatio: holeCount / n, plainD: boxBlur(maxFilter(d, w, h, 2), w, h, 2) };
}

// Paste the inpainted pixels into a full-res copy of the photo, only inside the (feathered) hole.
export function compositeFill(photo, filled, holeSoft, w, h) {
  const out = document.createElement('canvas'); out.width = photo.width; out.height = photo.height;
  const g = out.getContext('2d'); g.drawImage(photo, 0, 0);
  const layer = document.createElement('canvas'); layer.width = photo.width; layer.height = photo.height;
  const lg = layer.getContext('2d'); lg.imageSmoothingQuality = 'high'; lg.drawImage(filled, 0, 0, photo.width, photo.height);
  const mc = document.createElement('canvas'); mc.width = w; mc.height = h;
  const mg = mc.getContext('2d'), id = mg.createImageData(w, h);
  for (let i = 0; i < w * h; i++) { id.data[i * 4 + 3] = Math.min(255, holeSoft[i] * 1.6 * 255); }
  mg.putImageData(id, 0, 0);
  lg.globalCompositeOperation = 'destination-in'; lg.imageSmoothingQuality = 'high';
  lg.drawImage(mc, 0, 0, photo.width, photo.height);
  g.drawImage(layer, 0, 0);
  return out;
}

// Float 0..1 (top-down) → Float32 rows flipped bottom-up for WebGL (uploaded as 16-bit half floats,
// so there are no visible depth "steps").
export function toTex(a, w, h) {
  const out = new Float32Array(w * h);
  for (let y = 0; y < h; y++) { const s = y * w, t = (h - 1 - y) * w; for (let x = 0; x < w; x++) out[t + x] = Math.min(1, Math.max(0, a[s + x])); }
  return { data: out, w, h };
}

// Read a grey depth PNG into a float array (used for the bundled sample).
export async function depthFromImage(url) {
  const img = await loadBitmap(url);
  const px = pixels(img, img.width, img.height), out = new Float32Array(img.width * img.height);
  for (let i = 0; i < out.length; i++) out[i] = px[i * 4];
  return { data: out, w: img.width, h: img.height };
}

export async function loadBitmap(src) {
  if (src instanceof Blob) return await createImageBitmap(src, { imageOrientation: 'from-image' });
  const r = await fetch(src); return await createImageBitmap(await r.blob(), { imageOrientation: 'from-image' });
}

export function toCanvas(bmp, maxSide = 2048) {
  const s = Math.min(1, maxSide / Math.max(bmp.width, bmp.height));
  const c = document.createElement('canvas');
  c.width = Math.round(bmp.width * s); c.height = Math.round(bmp.height * s);
  c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height);
  return c;
}

// ---------- small image helpers ---------------------------------------------------------------

export function pixels(src, w, h) {
  const c = document.createElement('canvas'); c.width = w; c.height = h;
  const g = c.getContext('2d', { willReadFrequently: true }); g.imageSmoothingQuality = 'high';
  g.drawImage(src, 0, 0, w, h);
  return g.getImageData(0, 0, w, h).data;
}
function smooth(a, b, x) { const t = Math.min(1, Math.max(0, (x - a) / (b - a))); return t * t * (3 - 2 * t); }
function maxOf(a) { let m = -Infinity; for (let i = 0; i < a.length; i += 97) if (a[i] > m) m = a[i]; return m; }

function guidedFilter(I, p, w, h, r, eps) {
  const n = w * h, Ip = new Float32Array(n), II = new Float32Array(n);
  for (let i = 0; i < n; i++) { Ip[i] = I[i] * p[i]; II[i] = I[i] * I[i]; }
  const mI = boxBlur(I, w, h, r), mp = boxBlur(p, w, h, r), mIp = boxBlur(Ip, w, h, r), mII = boxBlur(II, w, h, r);
  const a = new Float32Array(n), b = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    const v = mII[i] - mI[i] * mI[i], cv = mIp[i] - mI[i] * mp[i];
    a[i] = cv / (v + eps); b[i] = mp[i] - a[i] * mI[i];
  }
  const ma = boxBlur(a, w, h, r), mb = boxBlur(b, w, h, r), q = new Float32Array(n);
  for (let i = 0; i < n; i++) q[i] = Math.min(1, Math.max(0, ma[i] * I[i] + mb[i]));
  return q;
}

function rankFilter(a, w, h, r, isMax) {
  const t = new Float32Array(a.length), o = new Float32Array(a.length);
  const pass = (src, dst, len, count, stride, step) => {
    // Van Herk / Gil-Werman style sliding window via a monotonic deque, O(n).
    const q = new Int32Array(len), vals = new Float32Array(len);
    for (let line = 0; line < count; line++) {
      const base = line * stride;
      let head = 0, tail = 0;
      for (let i = 0; i < len + r; i++) {
        if (i < len) {
          const v = src[base + i * step];
          while (tail > head && (isMax ? vals[tail - 1] <= v : vals[tail - 1] >= v)) tail--;
          q[tail] = i; vals[tail] = v; tail++;
        }
        const c = i - r;
        if (c >= 0) {
          while (q[head] < c - r) head++;
          dst[base + c * step] = vals[head];
        }
      }
    }
  };
  pass(a, t, w, h, w, 1);
  pass(t, o, h, w, 1, w);
  return o;
}
export function maxFilter(a, w, h, r) { return r > 0 ? rankFilter(a, w, h, r, true) : Float32Array.from(a); }
export function minFilter(a, w, h, r) { return r > 0 ? rankFilter(a, w, h, r, false) : Float32Array.from(a); }

export function boxBlur(a, w, h, r) {
  if (r <= 0) return Float32Array.from(a);
  const t = new Float32Array(a.length), o = new Float32Array(a.length), d = 2 * r + 1;
  for (let y = 0; y < h; y++) {
    let s = 0; for (let k = -r; k <= r; k++) s += a[y * w + Math.min(w - 1, Math.max(0, k))];
    for (let x = 0; x < w; x++) { t[y * w + x] = s / d; s += a[y * w + Math.min(w - 1, x + r + 1)] - a[y * w + Math.max(0, x - r)]; }
  }
  for (let x = 0; x < w; x++) {
    let s = 0; for (let k = -r; k <= r; k++) s += t[Math.min(h - 1, Math.max(0, k)) * w + x];
    for (let y = 0; y < h; y++) { o[y * w + x] = s / d; s += t[Math.min(h - 1, y + r + 1) * w + x] - t[Math.max(0, y - r) * w + x]; }
  }
  return o;
}

// Depth contrast curve: a softened histogram equalisation of the depth values (256-entry LUT).
// Spreads crowded depth ranges apart so the subject separates from what's behind it.
// `samples`: array of { data, get(i) } sources; accepts Float32Array (0..1) or half-float Uint16Array.
export function depthLUT(arrays, halfToFloat) {
  const hist = new Float64Array(256);
  for (const a of arrays) {
    const step = Math.max(1, Math.floor(a.length / 60000));
    for (let i = 0; i < a.length; i += step) {
      const v = halfToFloat && a instanceof Uint16Array ? halfToFloat(a[i]) : a[i];
      hist[Math.min(255, Math.max(0, Math.round(v * 255)))]++;
    }
  }
  // Square-root damping keeps it from over-flattening big uniform areas (sky, walls).
  let total = 0; for (let i = 0; i < 256; i++) { hist[i] = Math.sqrt(hist[i]); total += hist[i]; }
  const lut = new Float32Array(256); let acc = 0;
  for (let i = 0; i < 256; i++) { acc += hist[i]; lut[i] = total > 0 ? acc / total : i / 255; }
  // Keep the ends anchored: farthest stays far, nearest stays near.
  const lo = lut[0], hi = lut[255] - lo || 1;
  for (let i = 0; i < 256; i++) lut[i] = (lut[i] - lo) / hi;
  return lut;
}
