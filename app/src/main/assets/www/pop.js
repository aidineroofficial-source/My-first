// Pop Mode: automatic, subject-locked 3D motion that makes a photo look like a solid window with the
// subject coming out at you. Also picks the frame for the "frame-break" effect and exports loops.

import { GIFEncoder, quantize, applyPalette } from './lib/gifenc.esm.js';

export const LOOP_S = 4;   // seamless loop length (seconds): 4 orbit turns at ~1 per second, 1 dolly cycle

/**
 * Eye position (mm) for time t. The subject sits exactly at the glass (z = 0), so it stays still;
 * the background slides one way and anything nearer slides the other way.
 *  strength 0..1, style 'orbit' | 'orbitDolly' | 'dolly', imgW = image width on screen (mm),
 *  farZ = how far the farthest layer sits behind the glass (mm), D0 = home viewing distance (mm).
 */
export function popEye(t, { strength, style, imgW, farZ, D0 }) {
  const ph = ((t % LOOP_S) + LOOP_S) % LOOP_S / LOOP_S;
  // Background moves ~1% of the image width (0.5% … 1.6% with strength).
  const pct = 0.005 + 0.011 * strength;
  const Zf = Math.max(15, farZ);
  const A = pct * imgW * (D0 + Zf) / Zf;
  const w = 2 * Math.PI * 4 * ph;                           // 4 smooth turns per loop (≈1 per second)
  let x = A * Math.cos(w), y = 0.55 * A * Math.sin(w), z = D0;
  if (style === 'dolly') { x = 0; y = 0; }
  if (style !== 'orbit') {
    // "Vertigo" push-in: the eye moves toward the glass, so the subject plane keeps its size while the
    // background recedes. Sine-eased, one in-and-out per loop.
    const k = 0.10 + 0.16 * strength;
    z = D0 * (1 - k * 0.5 * (1 - Math.cos(2 * Math.PI * ph)));
  }
  return { x, y, z };
}

/**
 * Choose the frame (inner opening, 0..1 of the image, y down) so that the subject's nearest parts
 * cross it: head over the top edge, hands/near objects over the side or bottom edges.
 */
export function chooseFrame(pp) {
  // Classic "out of bounds" look: the frame sits close to the photo edges; the head rises over the
  // top edge and the nearest parts (hands, chest, held objects) come out over the bottom edge.
  const f = { x0: 0.06, y0: 0.06, x1: 0.94, y1: 0.94 };
  const s = pp.subj, n = pp.near;
  if (s && s.y0 < 0.3) f.y0 = Math.min(0.3, Math.max(0.06, s.y0 + 0.1 * (s.y1 - s.y0)));
  if (n && n.y1 > 0.8) f.y1 = Math.max(0.8, Math.min(0.9, n.y0 + 0.75 * (n.y1 - n.y0)));
  // A near part that sits right at a side (and isn't the whole body) breaks that side too.
  if (n && (n.x1 - n.x0) < 0.5) {
    if (n.x0 < 0.08) f.x0 = Math.min(0.14, n.x0 + 0.08);
    if (n.x1 > 0.92) f.x1 = Math.max(0.86, n.x1 - 0.08);
  }
  return f;
}

// ---------- Export ------------------------------------------------------------------------------

function pickMime() {
  const c = ['video/mp4;codecs=avc1.640028', 'video/mp4;codecs=avc1', 'video/mp4', 'video/webm;codecs=vp9', 'video/webm'];
  for (const m of c) if (window.MediaRecorder && MediaRecorder.isTypeSupported(m)) return m;
  return null;
}

/** Record one seamless loop of the live canvas as MP4 (or WebM if MP4 isn't supported). */
export async function exportVideo(canvas, restartLoop, onProgress) {
  const mime = pickMime();
  if (!mime) throw new Error('Video recording is not supported here');
  const stream = canvas.captureStream(60);
  const rec = new MediaRecorder(stream, { mimeType: mime, videoBitsPerSecond: 16_000_000 });
  const chunks = [];
  rec.ondataavailable = (e) => { if (e.data && e.data.size) chunks.push(e.data); };
  const done = new Promise((r) => { rec.onstop = r; });
  restartLoop();
  rec.start(250);
  const t0 = performance.now();
  await new Promise((r) => { const tick = () => { const p = (performance.now() - t0) / (LOOP_S * 1000); onProgress(Math.min(1, p)); if (p >= 1) r(); else setTimeout(tick, 100); }; tick(); });
  rec.stop(); await done;
  stream.getTracks().forEach((t) => t.stop());
  const type = mime.split(';')[0];
  return { blob: new Blob(chunks, { type }), ext: type === 'video/mp4' ? 'mp4' : 'webm', type };
}

/**
 * Render one loop frame-by-frame into a GIF. renderAt(t) must draw the scene for loop time t
 * synchronously; we copy the WebGL canvas right after drawing.
 */
export async function exportGif(canvas, renderAt, onProgress, { width = 360, fps = 20 } = {}) {
  const h = Math.round(width * canvas.height / canvas.width);
  const c = document.createElement('canvas'); c.width = width; c.height = h;
  const g = c.getContext('2d', { willReadFrequently: true });
  const gif = GIFEncoder();
  const frames = Math.round(LOOP_S * fps), delay = Math.round(1000 / fps);
  for (let i = 0; i < frames; i++) {
    renderAt(i / fps);
    g.drawImage(canvas, 0, 0, width, h);
    const data = g.getImageData(0, 0, width, h).data;
    const palette = quantize(data, 256, { format: 'rgb565' });
    gif.writeFrame(applyPalette(data, palette, 'rgb565'), width, h, { palette, delay, repeat: 0 });
    onProgress((i + 1) / frames);
    if (i % 3 === 2) await new Promise((r) => setTimeout(r, 0));
  }
  gif.finish();
  return { blob: new Blob([gif.bytes()], { type: 'image/gif' }), ext: 'gif', type: 'image/gif' };
}

/** Save to the phone gallery (Android app) or download (browser). Returns a short message. */
export async function saveBlob(blob, name, type) {
  if (window.OnyxNative && window.OnyxNative.saveBegin) {
    const id = window.OnyxNative.saveBegin(name, type);
    const buf = new Uint8Array(await blob.arrayBuffer()), CH = 384 * 1024;
    for (let i = 0; i < buf.length; i += CH) {
      let s = ''; const part = buf.subarray(i, i + CH);
      for (let j = 0; j < part.length; j += 0x8000) s += String.fromCharCode.apply(null, part.subarray(j, j + 0x8000));
      if (!window.OnyxNative.saveAppend(id, btoa(s))) throw new Error('save failed');
    }
    const r = window.OnyxNative.saveFinish(id);
    if (!r.startsWith('ok')) throw new Error(r);
    return 'Saved to ' + r.slice(3);
  }
  const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = name; a.click();
  return 'Downloaded ' + name;
}
