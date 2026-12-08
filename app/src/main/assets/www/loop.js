// Motion loops: record your head movement (and zoom) and replay it as a perfectly seamless loop.
//
// How the seam disappears: the recording is resampled evenly, its start-to-end drift is removed
// (so the last point equals the first), and each channel is fitted with a low-order Fourier series.
// A Fourier series is periodic by construction, so position AND speed match at the join — no cut,
// no jump, no hitch — and the low order also irons out hand/face jitter.

const CH = ['x', 'y', 'z', 'zoom'];
const N = 512;           // resample points
const MAX_REC = 30000;   // ms

export class MotionLoop {
  constructor() {
    this.state = 'idle';   // idle | rec | play
    this.samples = [];
    this.curve = null;
    this.phase0 = 0;
    this.load();
  }

  startRecording(now) { this.samples = []; this.state = 'rec'; this.t0 = now; }

  addSample(now, eye, zoom) {
    if (this.state !== 'rec') return;
    const t = now - this.t0;
    this.samples.push({ t, x: eye.x, y: eye.y, z: eye.z, zoom });
    if (t > MAX_REC) this.stopRecording(now);
  }

  get recSeconds() { return this.state === 'rec' && this.samples.length ? this.samples[this.samples.length - 1].t / 1000 : 0; }

  // smoothing 0..1 → how many harmonics to keep (fewer = silkier).
  stopRecording(now, smoothing = 0.5) {
    const s = this.samples;
    if (s.length < 10 || s[s.length - 1].t < 800) { this.state = 'idle'; return false; }
    this.curve = fitLoop(s, smoothing);
    this.curve.kind = 'recorded';
    this.state = 'play'; this.phase0 = now;
    this.save();
    return true;
  }

  refit(smoothing) {
    if (this.curve && this.curve.kind === 'recorded' && this.curve.raw) {
      const raw = this.curve.raw.map((r) => ({ t: r[0], x: r[1], y: r[2], z: r[3], zoom: r[4] }));
      this.curve = fitLoop(raw, smoothing); this.curve.kind = 'recorded'; this.save();
    }
  }

  preset(name, S, now) {
    const A = S.loopAmp, D = S.viewDist, Zm = S.loopZoom;
    const T = name === 'dolly' ? 6000 : 8000;
    // Each preset is a pure sum of sines, so it is seamless by construction.
    const P = {
      orbit: { x: [0, [A], [0]],  y: [0, [0], [A * 0.45]], z: [D, [], []], zoom: [0, [], []] },
      sway:  { x: [0, [0], [A]],  y: [0, [], []],          z: [D, [], []], zoom: [0, [], []] },
      dolly: { x: [0, [], []],    y: [0, [], []],          z: [D, [], []], zoom: [0, [0], [Zm]] },
      orbitDolly: { x: [0, [A], [0]], y: [0, [0], [A * 0.45]], z: [D, [], []], zoom: [0, [0, 0], [0, Zm * 0.8]] },
    }[name];
    if (!P) return;
    this.curve = { T, kind: name, ch: {} };
    for (const c of CH) this.curve.ch[c] = { a0: P[c][0], a: P[c][1], b: P[c][2] };
    this.state = 'play'; this.phase0 = now;
    this.save();
  }

  play(now) { if (this.curve) { this.state = 'play'; this.phase0 = now; } }
  stop() { if (this.state === 'rec') this.samples = []; this.state = 'idle'; }

  eval(now, speed = 1) {
    const c = this.curve, u = (((now - this.phase0) * speed) % c.T + c.T) % c.T / c.T;
    const out = {};
    for (const k of CH) {
      const f = c.ch[k]; let v = f.a0;
      for (let h = 0; h < f.a.length; h++) {
        const w = 2 * Math.PI * (h + 1) * u;
        v += f.a[h] * Math.cos(w) + f.b[h] * Math.sin(w);
      }
      out[k] = v;
    }
    return out;
  }

  save() { try { localStorage.setItem('onyxLoop', JSON.stringify(this.curve)); } catch {} }
  load() { try { const c = JSON.parse(localStorage.getItem('onyxLoop') || 'null'); if (c && c.ch && c.T) this.curve = c; } catch {} }
}

function fitLoop(samples, smoothing) {
  const T = samples[samples.length - 1].t - samples[0].t, t0 = samples[0].t;
  // Even resampling (linear interpolation).
  const R = {}; for (const c of CH) R[c] = new Float64Array(N);
  let j = 0;
  for (let i = 0; i < N; i++) {
    const t = t0 + T * i / N;
    while (j < samples.length - 2 && samples[j + 1].t < t) j++;
    const a = samples[j], b = samples[j + 1], f = b.t > a.t ? Math.min(1, Math.max(0, (t - a.t) / (b.t - a.t))) : 0;
    for (const c of CH) R[c][i] = a[c] + (b[c] - a[c]) * f;
  }
  const last = samples[samples.length - 1];
  // Harmonics: ~1 per second of recording, fewer when smoother. Never below 2.
  const K = Math.max(2, Math.min(24, Math.round((T / 1000) * (2.2 - 1.8 * smoothing))));
  const ch = {};
  for (const c of CH) {
    const v = R[c], end = last[c], start = v[0];
    // Remove drift so the loop closes exactly.
    for (let i = 0; i < N; i++) v[i] -= (end - start) * (i / N);
    let a0 = 0; for (let i = 0; i < N; i++) a0 += v[i]; a0 /= N;
    const a = [], b = [];
    for (let h = 1; h <= K; h++) {
      let sa = 0, sb = 0;
      for (let i = 0; i < N; i++) { const w = 2 * Math.PI * h * i / N; sa += v[i] * Math.cos(w); sb += v[i] * Math.sin(w); }
      // Gentle taper on high harmonics (Lanczos sigma) to avoid ringing.
      const sigma = h === 0 ? 1 : Math.sin(Math.PI * h / (K + 1)) / (Math.PI * h / (K + 1));
      a.push(2 * sa / N * sigma); b.push(2 * sb / N * sigma);
    }
    ch[c] = { a0, a, b };
  }
  // Keep a thinned copy of the raw recording so smoothing can be changed later.
  const step = Math.max(1, Math.floor(samples.length / 600));
  const raw = []; for (let i = 0; i < samples.length; i += step) { const s = samples[i]; raw.push([s.t, s.x, s.y, s.z, s.zoom]); }
  raw.push([last.t, last.x, last.y, last.z, last.zoom]);
  return { T: Math.max(800, T), ch, raw };
}
