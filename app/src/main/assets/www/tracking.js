// Head tracking: turns the front camera (or tilt / touch) into an eye position in
// millimetres, relative to the centre of the screen.
//   x → right, y → up (as the viewer sees the phone), z → out of the screen toward the viewer.

import { FilesetResolver, FaceLandmarker } from './lib/vision_bundle.mjs';

class LowPass {
  constructor() { this.y = null; }
  filter(x, a) { this.y = this.y === null ? x : this.y + a * (x - this.y); return this.y; }
}

// One Euro filter: smooth when still, responsive when moving fast.
class OneEuro {
  constructor(minCutoff = 1.2, beta = 0.01, dCutoff = 1.0) {
    this.minCutoff = minCutoff; this.beta = beta; this.dCutoff = dCutoff;
    this.x = new LowPass(); this.dx = new LowPass(); this.t = null; this.prev = null;
  }
  alpha(cutoff, dt) { const tau = 1 / (2 * Math.PI * cutoff); return 1 / (1 + tau / dt); }
  filter(x, t) {
    if (this.t === null) { this.t = t; this.prev = x; this.x.filter(x, 1); this.dx.filter(0, 1); return x; }
    const dt = Math.max(1e-3, (t - this.t) / 1000); this.t = t;
    const d = (x - this.prev) / dt; this.prev = x;
    const ed = this.dx.filter(d, this.alpha(this.dCutoff, dt));
    const cutoff = this.minCutoff + this.beta * Math.abs(ed);
    return this.x.filter(x, this.alpha(cutoff, dt));
  }
  get velocity() { return this.dx.y || 0; }
  reset() { this.x = new LowPass(); this.dx = new LowPass(); this.t = null; }
}

export class HeadTracker {
  constructor(S) {
    this.S = S;
    this.mode = 'none';
    this.eye = { x: 0, y: 0, z: S.viewDist };
    this.tracked = false;
    this.lastSeen = 0;
    this.status = 'Starting…';
    this.distanceMM = 0;
    this.filters = [new OneEuro(), new OneEuro(), new OneEuro()];
    this.offset = { x: 0, y: 0 };
    this.tilt = { beta: null, gamma: null, base: null };
    this.touch = { x: 0, y: 0, active: false };
    this.face = null;
    this.video = document.getElementById('cam');
    this._lastVideoTime = -1;
    this._onOrient = (e) => { this.tilt.beta = e.beta; this.tilt.gamma = e.gamma; };
    // Gyro: rotating the phone moves your eye relative to the screen instantly. The camera only sees
    // that ~60 ms later, so we add the gyro motion that happened since the camera frame was captured.
    this.gyro = [];
    this.gyroOK = false;
    this._onMotion = (e) => {
      const r = e.rotationRate; if (!r || r.beta === null) return;
      const now = performance.now(), dt = Math.min(0.05, (e.interval > 1 ? e.interval / 1000 : e.interval) || 0.016);
      this.gyro.push({ t: now, rx: (r.beta || 0) * dt * Math.PI / 180, ry: (r.gamma || 0) * dt * Math.PI / 180 });
      if (this.gyro.length > 120) this.gyro.splice(0, this.gyro.length - 120);
      this.gyroOK = true;
    };
    this.applySmoothing();
  }

  applySmoothing() {
    // Smoothing 0 → snappy, 1 → very smooth.
    const s = this.S.smoothing;
    const minCut = 3.0 * Math.pow(0.08, s);   // 3.0 Hz … 0.24 Hz
    for (const f of this.filters) { f.minCutoff = minCut; f.beta = 0.02; }
  }

  async setMode(mode) {
    if (mode === this.mode) return;
    this.mode = mode;
    for (const f of this.filters) f.reset();
    window.removeEventListener('deviceorientation', this._onOrient);
    window.removeEventListener('devicemotion', this._onMotion);
    if (mode !== 'face') this.stopCamera();
    if (mode === 'face') {
      window.addEventListener('devicemotion', this._onMotion);
      try { await this.startFace(); }
      catch (err) {
        console.error(err);
        this.status = 'Camera unavailable: ' + (err && err.message ? err.message : err);
        throw err;
      }
    } else if (mode === 'tilt') {
      this.tilt.base = null;
      window.addEventListener('deviceorientation', this._onOrient);
      this.status = 'Tilt the phone';
    } else if (mode === 'touch') {
      this.status = 'Drag on the screen';
    }
  }

  async startFace() {
    this.status = 'Starting camera…';
    if (!this.stream) {
      this.stream = await navigator.mediaDevices.getUserMedia({
        audio: false,
        video: { facingMode: 'user', width: { ideal: 640 }, height: { ideal: 480 }, frameRate: { ideal: 30 } },
      });
      this.video.srcObject = this.stream;
      await this.video.play();
    }
    if (!this.face) {
      this.status = 'Loading face tracker…';
      const fileset = await FilesetResolver.forVisionTasks(new URL('./lib/mp-wasm', location.href).href);
      const opts = (delegate) => ({
        baseOptions: { modelAssetPath: new URL('./models/face_landmarker.task', location.href).href, delegate },
        runningMode: 'VIDEO', numFaces: 1,
        minFaceDetectionConfidence: 0.5, minFacePresenceConfidence: 0.5, minTrackingConfidence: 0.5,
      });
      try { this.face = await FaceLandmarker.createFromOptions(fileset, opts('GPU')); this.delegate = 'GPU'; }
      catch (e) { console.warn('GPU delegate failed, using CPU', e); this.face = await FaceLandmarker.createFromOptions(fileset, opts('CPU')); this.delegate = 'CPU'; }
    }
    this.status = 'Looking for your face…';
  }

  stopCamera() {
    if (this.stream) { for (const t of this.stream.getTracks()) t.stop(); this.stream = null; this.video.srcObject = null; }
  }

  recenter() {
    if (this.mode === 'face' && this.tracked) {
      this.S.viewDist = Math.round(this.raw.z);
      this.offset = { x: this.raw.x, y: this.raw.y };
    } else if (this.mode === 'tilt') {
      this.tilt.base = null;
    } else if (this.mode === 'touch') {
      this.touch.x = 0; this.touch.y = 0;
    }
  }

  // Convert MediaPipe landmarks into an eye position (mm) relative to the screen centre.
  faceToEye(lm) {
    const S = this.S, v = this.video;
    const vw = v.videoWidth, vh = v.videoHeight;
    let L, R;
    if (lm.length >= 478) { L = lm[468]; R = lm[473]; }                 // iris centres
    else { L = avg(lm[33], lm[133]); R = avg(lm[362], lm[263]); }       // eye corners
    const mx = (L.x + R.x) / 2 * vw, my = (L.y + R.y) / 2 * vh;
    const dx = (R.x - L.x) * vw, dy = (R.y - L.y) * vh, dz = (R.z - L.z) * vw;
    const ipdPx = Math.max(4, Math.hypot(dx, dy, dz));
    const diag = Math.hypot(vw, vh);
    const f = (diag / 2) / Math.tan((S.fov * Math.PI / 180) / 2);       // focal length in px
    const Z = f * S.ipd / ipdPx;                                          // distance, mm
    const X = (mx - vw / 2) * Z / f;
    const Y = (my - vh / 2) * Z / f;
    // The front camera image is not mirrored: when you move to your right, you move to the image's left.
    const sx = S.invertX ? 1 : -1, sy = S.invertY ? 1 : -1;
    return { x: sx * X, y: sy * Y + S.camOffset, z: Z };
  }

  update(now, screen) {
    const S = this.S;
    let target = null;

    if (this.mode === 'face' && this.face && this.video.readyState >= 2) {
      if (this.video.currentTime !== this._lastVideoTime) {
        this._lastVideoTime = this.video.currentTime;
        let res = null;
        try { res = this.face.detectForVideo(this.video, now); } catch (e) { console.warn(e); }
        if (res && res.faceLandmarks && res.faceLandmarks.length) {
          const e = this.faceToEye(res.faceLandmarks[0]);
          this.raw = e;
          this.lastSeen = now;
          this.captureT = now - this.S.camLatency;   // when this frame was actually taken
          this.tracked = true;
          const t = [
            this.filters[0].filter(e.x, now),
            this.filters[1].filter(e.y, now),
            this.filters[2].filter(e.z, now),
          ];
          this.filtered = { x: t[0], y: t[1], z: t[2] };
          this.distanceMM = t[2];
          this.status = `Face · ${(t[2] / 10).toFixed(0)} cm`;
        } else if (now - this.lastSeen > 350) {
          this.tracked = false;
          this.status = 'Looking for your face…';
        }
      }
      if (this.tracked && this.filtered) {
        let gx = 0, gy = 0, lead = 0.04 * S.predict;
        if (S.gyroAssist && this.gyroOK) {
          // Sum phone rotation since the camera frame was captured -> instant eye shift.
          let rx = 0, ry = 0;
          for (const g of this.gyro) if (g.t > this.captureT) { rx += g.rx; ry += g.ry; }
          const Z = this.filtered.z, sx = S.invertX ? -1 : 1, sy = S.invertY ? -1 : 1;
          gx = sx * -Z * ry; gy = sy * Z * rx;
          lead *= 0.35;                               // gyro covers most of the lag; keep a little prediction
        }
        target = {
          x: this.filtered.x + this.filters[0].velocity * lead - this.offset.x + gx,
          y: this.filtered.y + this.filters[1].velocity * lead - this.offset.y + gy,
          z: Math.max(120, this.filtered.z),
        };
      }
    } else if (this.mode === 'tilt' && this.tilt.beta !== null) {
      if (!this.tilt.base) this.tilt.base = { beta: this.tilt.beta, gamma: this.tilt.gamma };
      const db = (this.tilt.beta - this.tilt.base.beta) * Math.PI / 180;
      let dg = (this.tilt.gamma - this.tilt.base.gamma) * Math.PI / 180;
      const D = S.viewDist;
      const sx = S.invertX ? -1 : 1, sy = S.invertY ? -1 : 1;
      target = { x: sx * -D * Math.sin(clamp(dg, -1, 1)), y: sy * D * Math.sin(clamp(db, -1, 1)), z: D };
      this.tracked = true;
      this.status = 'Tilt';
    } else if (this.mode === 'touch') {
      target = { x: this.touch.x, y: this.touch.y, z: S.viewDist };
      this.tracked = this.touch.active;
      this.status = 'Touch · drag to look around';
    }

    // Exaggerate sideways motion if asked (1 = physically correct).
    if (target) { target.x *= S.boost; target.y *= S.boost; }

    // Ease toward the target (or back to centre when the face is lost).
    const goal = target || { x: 0, y: 0, z: S.viewDist };
    const k = target ? 1 : 0.04;
    this.eye.x += (goal.x - this.eye.x) * k;
    this.eye.y += (goal.y - this.eye.y) * k;
    this.eye.z += (goal.z - this.eye.z) * k;
    return this.eye;
  }
}

function avg(a, b) { return { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2, z: (a.z + b.z) / 2 }; }
function clamp(v, a, b) { return Math.max(a, Math.min(b, v)); }
