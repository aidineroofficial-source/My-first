// On-device depth estimation (Depth Anything V2 Small, int8) + depth-map clean-up.

const MODEL_URL = './models/depth_anything_v2_small_q8.onnx';
const SIZE = 518;
const MEAN = [0.485, 0.456, 0.406], STD = [0.229, 0.224, 0.225];

export class DepthEstimator {
  constructor() { this.session = null; this.loading = null; }

  async init(onStatus = () => {}) {
    if (this.session) return;
    if (this.loading) return this.loading;
    this.loading = (async () => {
      onStatus('Loading depth AI…');
      const ort = await import('./lib/ort.wasm.bundle.min.mjs');
      ort.env.wasm.wasmPaths = new URL('./lib/', location.href).href;
      ort.env.wasm.numThreads = self.crossOriginIsolated ? Math.min(4, navigator.hardwareConcurrency || 2) : 1;
      const buf = await (await fetch(MODEL_URL)).arrayBuffer();
      onStatus('Preparing depth AI…');
      this.session = await ort.InferenceSession.create(buf, { executionProviders: ['wasm'], graphOptimizationLevel: 'all' });
      this.ort = ort;
    })();
    return this.loading;
  }

  // source: canvas / image / ImageBitmap. Returns { data: Float32Array (near = bigger), w, h }.
  async estimate(source, onStatus = () => {}) {
    await this.init(onStatus);
    onStatus('Measuring depth…');
    const c = document.createElement('canvas'); c.width = SIZE; c.height = SIZE;
    const g = c.getContext('2d', { willReadFrequently: true });
    g.drawImage(source, 0, 0, SIZE, SIZE);
    const px = g.getImageData(0, 0, SIZE, SIZE).data;
    const n = SIZE * SIZE, input = new Float32Array(3 * n);
    for (let i = 0; i < n; i++) {
      input[i]         = (px[i * 4]     / 255 - MEAN[0]) / STD[0];
      input[i + n]     = (px[i * 4 + 1] / 255 - MEAN[1]) / STD[1];
      input[i + 2 * n] = (px[i * 4 + 2] / 255 - MEAN[2]) / STD[2];
    }
    const t0 = performance.now();
    const feeds = { [this.session.inputNames[0]]: new this.ort.Tensor('float32', input, [1, 3, SIZE, SIZE]) };
    const out = await this.session.run(feeds);
    const data = out[this.session.outputNames[0]].data;
    this.lastMs = performance.now() - t0;
    return { data: Float32Array.from(data), w: SIZE, h: SIZE };
  }
}

// Read a grey depth PNG into a float array (used for the bundled sample).
export async function depthFromImage(url) {
  const img = await loadBitmap(url);
  const c = document.createElement('canvas'); c.width = img.width; c.height = img.height;
  const g = c.getContext('2d', { willReadFrequently: true }); g.drawImage(img, 0, 0);
  const px = g.getImageData(0, 0, c.width, c.height).data;
  const out = new Float32Array(c.width * c.height);
  for (let i = 0; i < out.length; i++) out[i] = px[i * 4];
  return { data: out, w: c.width, h: c.height };
}

// Normalise, push foreground edges outward (so stretching happens on the background,
// not on the subject), then smooth. Output: Uint8 rows flipped bottom-up for WebGL.
export function processDepth({ data, w, h }, { dilate = 3, blur = 2 } = {}) {
  const n = w * h;
  // Robust min/max via percentiles.
  const sorted = Float32Array.from(data).sort();
  const lo = sorted[Math.floor(n * 0.01)], hi = sorted[Math.floor(n * 0.995)];
  const range = Math.max(1e-6, hi - lo);
  let a = new Float32Array(n);
  for (let i = 0; i < n; i++) a[i] = Math.min(1, Math.max(0, (data[i] - lo) / range));

  if (dilate > 0) a = maxFilter(a, w, h, dilate);
  for (let p = 0; p < 2; p++) a = boxBlur(a, w, h, blur);

  const out = new Uint8Array(n);
  for (let y = 0; y < h; y++) {
    const src = y * w, dst = (h - 1 - y) * w;
    for (let x = 0; x < w; x++) out[dst + x] = Math.round(a[src + x] * 255);
  }
  return { data: out, w, h };
}

function maxFilter(a, w, h, r) {
  const t = new Float32Array(a.length), o = new Float32Array(a.length);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let m = 0; for (let k = -r; k <= r; k++) { const xx = Math.min(w - 1, Math.max(0, x + k)); const v = a[y * w + xx]; if (v > m) m = v; }
    t[y * w + x] = m;
  }
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let m = 0; for (let k = -r; k <= r; k++) { const yy = Math.min(h - 1, Math.max(0, y + k)); const v = t[yy * w + x]; if (v > m) m = v; }
    o[y * w + x] = m;
  }
  return o;
}

function boxBlur(a, w, h, r) {
  if (r <= 0) return a;
  const t = new Float32Array(a.length), o = new Float32Array(a.length), d = 2 * r + 1;
  for (let y = 0; y < h; y++) {
    let s = 0; for (let k = -r; k <= r; k++) s += a[y * w + Math.min(w - 1, Math.max(0, k))];
    for (let x = 0; x < w; x++) {
      t[y * w + x] = s / d;
      s += a[y * w + Math.min(w - 1, x + r + 1)] - a[y * w + Math.max(0, x - r)];
    }
  }
  for (let x = 0; x < w; x++) {
    let s = 0; for (let k = -r; k <= r; k++) s += t[Math.min(h - 1, Math.max(0, k)) * w + x];
    for (let y = 0; y < h; y++) {
      o[y * w + x] = s / d;
      s += t[Math.min(h - 1, y + r + 1) * w + x] - t[Math.max(0, y - r) * w + x];
    }
  }
  return o;
}

export async function loadBitmap(src) {
  if (src instanceof Blob) return await createImageBitmap(src, { imageOrientation: 'from-image' });
  const r = await fetch(src); return await createImageBitmap(await r.blob(), { imageOrientation: 'from-image' });
}

// Downscale big photos so textures stay fast on the GPU.
export function toCanvas(bmp, maxSide = 2048) {
  const s = Math.min(1, maxSide / Math.max(bmp.width, bmp.height));
  const c = document.createElement('canvas');
  c.width = Math.round(bmp.width * s); c.height = Math.round(bmp.height * s);
  c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height);
  return c;
}
