// Video → 3D. Depth is measured on keyframes (e.g. 10 per second) in the background AI worker,
// then smoothed over time (no flicker) and blended between keyframes during playback, so motion
// stays fluid at the video's full frame rate. Results are cached, so reopening a clip is instant.

import { DepthEstimator, maxFilter, boxBlur } from './depth.js';
import * as THREE from './lib/three.module.js';

export const QUALITY = {
  fast:     { fps: 6,  long: 252, label: 'Fast' },
  balanced: { fps: 10, long: 336, label: 'Balanced' },
  best:     { fps: 15, long: 434, label: 'Best' },
};
const MAX_SEC = 30;
const est = new DepthEstimator();

export async function openVideo(file) {
  const v = document.createElement('video');
  v.muted = true; v.playsInline = true; v.preload = 'auto'; v.loop = true; v.crossOrigin = 'anonymous';
  v.src = URL.createObjectURL(file);
  await new Promise((res, rej) => { v.onloadedmetadata = res; v.onerror = () => rej(new Error('This video format is not supported')); });
  if (v.readyState < 2) await new Promise((r) => { v.onloadeddata = r; setTimeout(r, 3000); });
  return v;
}

// Returns { frames: Uint16Array[] (half-float depth, rows bottom-up), w, h, fps, n, duration }.
export async function convertVideo(file, v, quality, onProgress, isCancelled) {
  const Q = QUALITY[quality] || QUALITY.balanced;
  const duration = Math.min(v.duration || 0, MAX_SEC);
  if (!(duration > 0.2)) throw new Error('Could not read the video length');
  const key = `${file.name}|${file.size}|${file.lastModified}|${Q.fps}|${Q.long}`;
  const cached = await cacheGet(key);
  if (cached) return cached;

  const n = Math.max(2, Math.round(duration * Q.fps));
  const raws = [];
  const t0 = performance.now();
  for (let i = 0; i < n; i++) {
    if (isCancelled()) throw new Error('cancelled');
    await seek(v, Math.min(duration - 0.02, i / Q.fps));
    raws.push(await est.estimate(v, () => {}, Q.long));
    const el = (performance.now() - t0) / 1000, eta = el / (i + 1) * (n - i - 1);
    onProgress((i + 1) / n, eta);
  }
  const { w, h } = raws[0];

  // Per-frame range, smoothed over time so brightness of depth doesn't "pump".
  const lo = [], hi = [];
  for (const r of raws) { const [a, b] = range(r.data); lo.push(a); hi.push(b); }
  const sm = (arr) => arr.map((_, i) => { let s = 0, c = 0; for (let k = -5; k <= 5; k++) { const j = i + k; if (j >= 0 && j < arr.length) { s += arr[j]; c++; } } return s / c; });
  const L = sm(lo), H = sm(hi);
  const norm = raws.map((r, i) => {
    const out = new Float32Array(w * h), rg = Math.max(1e-6, H[i] - L[i]);
    for (let p = 0; p < out.length; p++) out[p] = Math.min(1, Math.max(0, (r.data[p] - L[i]) / rg));
    return out;
  });
  // Temporal smoothing (wraps around, so the loop point is seamless too) + light spatial clean-up.
  const frames = [];
  for (let i = 0; i < n; i++) {
    const a = norm[(i - 1 + n) % n], b = norm[i], c = norm[(i + 1) % n];
    let f = new Float32Array(w * h);
    for (let p = 0; p < f.length; p++) f[p] = 0.25 * a[p] + 0.5 * b[p] + 0.25 * c[p];
    f = boxBlur(maxFilter(f, w, h, 1), w, h, 1);
    const half = new Uint16Array(w * h);
    for (let y = 0; y < h; y++) { const s = y * w, t = (h - 1 - y) * w; for (let x = 0; x < w; x++) half[t + x] = THREE.DataUtils.toHalfFloat(f[s + x]); }
    frames.push(half);
  }
  const result = { frames, w, h, fps: Q.fps, n, duration };
  cachePut(key, result).catch(() => {});
  return result;
}

function range(d) {
  const step = Math.max(1, Math.floor(d.length / 4000)), s = [];
  for (let i = 0; i < d.length; i += step) s.push(d[i]);
  s.sort((a, b) => a - b);
  return [s[Math.floor(s.length * 0.01)], s[Math.floor(s.length * 0.995)]];
}

function seek(v, t) {
  return new Promise((res) => {
    let done = false;
    const fin = () => { if (done) return; done = true; v.removeEventListener('seeked', onSeek); res(); };
    const onSeek = () => {
      if (v.requestVideoFrameCallback) { v.requestVideoFrameCallback(() => fin()); setTimeout(fin, 250); } else fin();
    };
    v.addEventListener('seeked', onSeek);
    v.currentTime = t;
    setTimeout(fin, 4000);
  });
}

// ---------- tiny IndexedDB cache (keeps the 5 most recent clips) ----------------------------------

function db() {
  return new Promise((res, rej) => {
    const r = indexedDB.open('onyxDepth', 1);
    r.onupgradeneeded = () => r.result.createObjectStore('video');
    r.onsuccess = () => res(r.result); r.onerror = () => rej(r.error);
  });
}
async function cacheGet(key) {
  try {
    const d = await db();
    const v = await new Promise((res) => { const q = d.transaction('video').objectStore('video').get(key); q.onsuccess = () => res(q.result); q.onerror = () => res(null); });
    if (!v) return null;
    const frames = [], len = v.w * v.h;
    for (let i = 0; i < v.n; i++) frames.push(new Uint16Array(v.buf, i * len * 2, len));
    return { frames, w: v.w, h: v.h, fps: v.fps, n: v.n, duration: v.duration };
  } catch { return null; }
}
async function cachePut(key, r) {
  const d = await db(), len = r.w * r.h, buf = new Uint16Array(len * r.n);
  r.frames.forEach((f, i) => buf.set(f, i * len));
  const store = d.transaction('video', 'readwrite').objectStore('video');
  const keys = await new Promise((res) => { const q = store.getAllKeys(); q.onsuccess = () => res(q.result || []); q.onerror = () => res([]); });
  for (const k of keys.slice(0, Math.max(0, keys.length - 4))) store.delete(k);
  store.put({ w: r.w, h: r.h, fps: r.fps, n: r.n, duration: r.duration, buf: buf.buffer, t: Date.now() }, key);
}

// ---------- Native background conversion (Android app) ------------------------------------------

// Parse an .odv file made by the native converter: 32-byte header + half-float keyframes.
export function parseODV(buf) {
  const dv = new DataView(buf);
  if (dv.getUint8(0) !== 79 || dv.getUint8(3) !== 49) throw new Error('bad 3D video file');
  const w = dv.getInt32(4, true), h = dv.getInt32(8, true), n = dv.getInt32(12, true);
  const fps = dv.getFloat32(16, true), duration = dv.getFloat32(20, true);
  const frames = []; for (let i = 0; i < n; i++) frames.push(new Uint16Array(buf, 32 + i * w * h * 2, w * h));
  return { frames, w, h, n, fps, duration };
}

export async function openNativeVideo(id) {
  const depthP = fetch('./media/depth/' + id).then((r) => { if (!r.ok) throw new Error('3D data missing'); return r.arrayBuffer(); });
  const v = document.createElement('video');
  v.muted = true; v.playsInline = true; v.preload = 'auto'; v.loop = true;
  const tryLoad = (src, ms) => new Promise((res, rej) => {
    const t = setTimeout(() => rej(new Error('timeout')), ms);
    v.onloadedmetadata = () => { clearTimeout(t); res(); };
    v.onerror = () => { clearTimeout(t); rej(new Error('media error')); };
    v.src = src;
  });
  try { await tryLoad('./media/video/' + id, 6000); }
  catch {
    // Fallback: read the whole clip into memory (always works, uses more RAM).
    const r = await fetch('./media/video/' + id);
    if (!r.ok) throw new Error('Could not open the original video (moved or deleted?)');
    await tryLoad(URL.createObjectURL(await r.blob()), 15000).catch(() => { throw new Error('Could not play this video'); });
  }
  if (v.readyState < 2) await new Promise((r) => { v.onloadeddata = r; setTimeout(r, 3000); });
  return { video: v, depth: parseODV(await depthP) };
}
