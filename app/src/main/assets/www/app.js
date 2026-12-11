// Onyx Depth — glasses-free 3D on a phone screen using head-tracked motion parallax.
// The screen is treated as a real window: every frame we render from where your eyes
// actually are (off-axis projection), so near things slide past far things as you move.

import * as THREE from './lib/three.module.js';
import { HeadTracker } from './tracking.js';
import { DepthEstimator, Inpainter, NATIVE, cancelFill, depthFromImage, prepareDepth, buildLayers, compositeFill, toTex, loadBitmap, toCanvas, depthLUT, Matter, buildPopLayers } from './depth.js';
import { popEye, chooseFrame, exportVideo, exportGif, saveBlob, LOOP_S } from './pop.js';
import { RoomScene, PhotoScene, VideoScene } from './scenes.js';
import { openVideo, convertVideo, QUALITY, openNativeVideo } from './video.js';
import { MotionLoop } from './loop.js';

// ---------- Settings --------------------------------------------------------------------------

const DEFAULTS = {
  scene: 'room', track: 'face',
  depth: 150, pop: 0.45, boost: 1.25, smoothing: 0.45, predict: 1.0, relight: 0.3, eq: 0.6,
  fit: 'fill', showCam: false, showStats: false, layers: true, frame: true, gyroAssist: true, camLatency: 60,
  viewDist: 350, fov: 84, ipd: 63, camOffset: 72, invertX: false, invertY: false,
  videoQuality: 'balanced', sound: false,
  popStrength: 0.6, popStyle: 'orbitDolly', popFrame: true,
  zoom: 0, loopSpeed: 1, loopSmooth: 0.5, loopAmp: 60, loopZoom: 70,
};
// Settings version: bump to push new defaults over values saved by older versions.
const SETTINGS_VERSION = 2;
const stored = readStore();
if ((stored.v || 1) < SETTINGS_VERSION) { for (const k of ['depth', 'pop', 'boost', 'relight', 'eq']) delete stored[k]; }
const S = Object.assign({}, DEFAULTS, stored, { v: SETTINGS_VERSION });
function readStore() { try { return JSON.parse(localStorage.getItem('onyxDepth') || '{}'); } catch { return {}; } }
function save() { try { localStorage.setItem('onyxDepth', JSON.stringify(S)); } catch {} }

// ---------- Physical screen size (mm) ----------------------------------------------------------

function screenMM() {
  const dpr = window.devicePixelRatio || 1;
  let info = null;
  try { if (window.OnyxNative) info = JSON.parse(window.OnyxNative.screenInfo()); } catch {}
  if (info && info.xdpi > 50 && info.ydpi > 50) {
    return { W: innerWidth * dpr / info.xdpi * 25.4, H: innerHeight * dpr / info.ydpi * 25.4 };
  }
  // Fallback: Android's 160 dp per inch.
  return { W: innerWidth * 25.4 / 160, H: innerHeight * 25.4 / 160 };
}

// ---------- Renderer / camera --------------------------------------------------------------------

const canvas = document.getElementById('gl');
const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, powerPreference: 'high-performance' });
renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
renderer.outputColorSpace = THREE.SRGBColorSpace;
renderer.setClearColor(0x000000, 1);
renderer.shadowMap.enabled = true;
renderer.shadowMap.type = THREE.PCFShadowMap;

const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera();

const room = new RoomScene();
const photo = new PhotoScene();
const vscene = new VideoScene();
scene.add(room.group, photo.group, vscene.group);

let SCREEN = screenMM();

function applyOffAxis(eye) {
  const { W, H } = SCREEN;
  const n = 4, f = 5000, ez = Math.max(60, eye.z);
  const l = (-W / 2 - eye.x) * n / ez, r = (W / 2 - eye.x) * n / ez;
  const b = (-H / 2 - eye.y) * n / ez, t = (H / 2 - eye.y) * n / ez;
  camera.projectionMatrix.makePerspective(l, r, t, b, n, f);
  camera.projectionMatrixInverse.copy(camera.projectionMatrix).invert();
  camera.position.set(eye.x, eye.y, ez);
  camera.quaternion.identity();
  camera.updateMatrixWorld(true);
}

function resize() {
  renderer.setSize(innerWidth, innerHeight, false);
  SCREEN = screenMM();
  room.build(SCREEN.W, SCREEN.H);
  if (photo.mesh) photo.layout(SCREEN.W, SCREEN.H, S);
  vscene.layout(SCREEN.W, SCREEN.H, S);
}
window.addEventListener('resize', resize);

// ---------- Tracking ----------------------------------------------------------------------------

const tracker = new HeadTracker(S);

async function setTrack(mode) {
  S.track = mode; save(); syncUI();
  try { await tracker.setMode(mode); }
  catch (e) {
    if (S.track !== mode) return;   // user already picked something else
    toast('Face tracking needs the camera — switched to Tilt.');
    S.track = 'tilt'; save(); syncUI(); await tracker.setMode('tilt');
  }
}

// Gestures: one finger drags the virtual eye (Touch mode); two fingers pinch to zoom the depth
// (the whole scene moves toward / away from you behind the glass); double-tap resets zoom.
let drag = null, pinch = null, lastTap = 0;
const pts = new Map();
const zoomMax = () => S.viewDist * 0.55;
canvas.addEventListener('pointerdown', (e) => {
  pts.set(e.pointerId, { x: e.clientX, y: e.clientY });
  if (pts.size === 2) {
    const [a, b] = [...pts.values()];
    pinch = { d: Math.hypot(a.x - b.x, a.y - b.y), z: S.zoom }; drag = null; tracker.touch.active = false;
    return;
  }
  const now = performance.now();
  if (now - lastTap < 300) { S.zoom = 0; save(); syncUI(); toast('Zoom reset'); }
  lastTap = now;
  if (S.track === 'touch') { drag = { x: e.clientX, y: e.clientY, ox: tracker.touch.x, oy: tracker.touch.y }; tracker.touch.active = true; }
});
window.addEventListener('pointermove', (e) => {
  if (pts.has(e.pointerId)) pts.set(e.pointerId, { x: e.clientX, y: e.clientY });
  if (pinch && pts.size >= 2) {
    const [a, b] = [...pts.values()];
    const r = Math.hypot(a.x - b.x, a.y - b.y) / Math.max(1, pinch.d);
    S.zoom = Math.max(-300, Math.min(zoomMax(), pinch.z + 160 * Math.log(r)));
    return;
  }
  if (!drag) return;
  const k = 300 / Math.min(innerWidth, innerHeight);
  tracker.touch.x = drag.ox + (e.clientX - drag.x) * k;
  tracker.touch.y = drag.oy - (e.clientY - drag.y) * k;
});
const endPtr = (e) => {
  pts.delete(e.pointerId);
  if (pinch && pts.size < 2) { pinch = null; save(); syncUI(); }
  if (pts.size === 0) { drag = null; tracker.touch.active = false; }
};
window.addEventListener('pointerup', endPtr);
window.addEventListener('pointercancel', endPtr);

// ---------- Motion loop ------------------------------------------------------------------------

const loop = new MotionLoop();
function recTap() {
  const now = performance.now();
  if (loop.state === 'idle') { loop.startRecording(now); toast('Recording — move your head (or pinch). Tap again to loop it.'); }
  else if (loop.state === 'rec') {
    if (loop.stopRecording(now, S.loopSmooth)) toast(`Looping ${(loop.curve.T / 1000).toFixed(1)} s — tap to stop`);
    else toast('Too short — record at least 1 second');
  } else { loop.stop(); toast('Live'); }
  syncUI();
}
function playPreset(name) { loop.preset(name, S, performance.now()); panel.classList.add('hidden'); syncUI(); }

// ---------- Photos ------------------------------------------------------------------------------

const estimator = new DepthEstimator();
const inpainter = new Inpainter();
let photoToken = 0, enhanceMsg = '';
let current = null;   // { canvas, L } for the photo on screen
const nextFrame = () => new Promise((r) => requestAnimationFrame(() => setTimeout(r, 0)));

async function showPhoto(canvasImg, depthRaw) {
  const token = ++photoToken;
  cancelFill();   // never make a new photo wait behind the previous photo's fill
  busy('Building 3D…');
  await nextFrame();
  const prepared = depthRaw ? prepareDepth(depthRaw, canvasImg) : current.prepared;
  if (S.scene === 'pop') { current = { canvas: canvasImg, prepared }; busy(null); return runPop(token); }
  const L = buildLayers(prepared);
  current = { canvas: canvasImg, L, prepared };
  photo.setPop(null);
  // 1) Show it in 3D right away.
  photo.setSimple(canvasImg, toTex(L.plainD, L.w, L.h), renderer);
  photo.setLut(depthLUT([L.plainD]));
  photo.layout(SCREEN.W, SCREEN.H, S);
  setScene('photo');
  busy(null);
  // 2) In the background, cut the subject out and AI-fill what's hidden behind it.
  if (S.layers) enhance(token);
}

// ---------- Pop Mode ------------------------------------------------------------------------------
const matter = new Matter();
let popT0 = performance.now(), exporting = false;

async function runPop(token) {
  const c = current; if (!c || !c.prepared) return;
  const t0 = performance.now();
  busy('Cutting out the subject…');
  let matte = null;
  try { matte = await matter.matte(c.canvas, c.prepared.w, c.prepared.h); } catch (e) { console.warn('matte failed, depth-only cutout', e); }
  if (token !== photoToken) return;
  busy('Building 3D layers…'); await nextFrame();
  const P = buildPopLayers(c.prepared, matte, c.canvas);
  c.P = P; c.L = P;
  photo.setLayers(c.canvas, P.quickBg, { fgD: toTex(P.fgD, P.w, P.h), bgD: toTex(P.bgD, P.w, P.h), alpha: toTex(P.alpha, P.w, P.h) }, renderer);
  photo.setLut(depthLUT([P.plainD]));
  applyPopParams();
  photo.layout(SCREEN.W, SCREEN.H, Object.assign({}, S, { fit: 'fit' }));
  room.group.visible = false; photo.group.visible = true;
  popT0 = performance.now();
  busy(null);
  if (S.showStats) toast(`Pop ready in ${((performance.now() - t0) / 1000).toFixed(1)} s${P.person ? ' · person cutout' : ''}`);
  // Upgrade the instant fill with the AI fill in the background.
  if (S.layers && P.holeRatio > 0.002) {
    try {
      enhanceMsg = 'Refining background…';
      const filled = await inpainter.fill(c.canvas, P.hole, P.w, P.h);
      if (token !== photoToken || S.scene !== 'pop') { enhanceMsg = ''; return; }
      const bg = compositeFill(c.canvas, filled, P.holeSoft, P.w, P.h);
      photo.setLayers(c.canvas, bg, { fgD: toTex(P.fgD, P.w, P.h), bgD: toTex(P.bgD, P.w, P.h), alpha: toTex(P.alpha, P.w, P.h) }, renderer);
      photo.layout(SCREEN.W, SCREEN.H, Object.assign({}, S, { fit: 'fit' }));
    } catch (e) { if (String(e && e.message) !== 'cancelled') console.warn(e); }
    enhanceMsg = '';
  }
}

function applyPopParams() {
  const P = current && current.P; if (!P) return;
  photo.setPop({ frameOn: S.popFrame, frame: chooseFrame(P), pivot: P.pivot, dof: 0.25 + 0.45 * S.popStrength,
                 shadow: toTex(P.shadow, P.w, P.h), shadowAmt: 0.3 + 0.2 * S.popStrength });
}

/** Settings + eye for Pop Mode at loop time t (seconds). */
function popState(t) {
  const P = current.P, k = S.popStrength;
  const eq = 0.45 + 0.45 * k, depth = 110 + 230 * k;
  const pv = photo.remap(P.pivot, eq);
  const S2 = Object.assign({}, S, { depth, eq, pop: 1 - pv, fit: 'fit' });
  const imgW = photo.fgMat.uniforms.uRect.value.z;
  const eye = popEye(t, { strength: k, style: S.popStyle, imgW, farZ: depth * pv, D0: S.viewDist });
  return { S2, eye };
}

function renderPopAt(t) {
  const { S2, eye } = popState(t);
  room.group.position.z = 0; photo.group.position.z = 0; photo.group.updateMatrixWorld();
  applyOffAxis(eye); photo.update(S2, eye); renderer.render(scene, camera);
}

async function doExport(kind) {
  if (!(current && current.P) || exporting) return;
  exporting = true; panel.classList.add('hidden');
  try {
    let out;
    if (kind === 'gif') {
      out = await exportGif(canvas, (t) => renderPopAt(t), (p) => busy(`Making GIF… ${Math.round(p * 100)}%`));
    } else {
      busy('Recording video…');
      exporting = false;   // MP4 records the live animation
      out = await exportVideo(canvas, () => { popT0 = performance.now(); }, (p) => busy(`Recording ${LOOP_S}-second loop… ${Math.round(p * 100)}%`));
    }
    busy('Saving…');
    const name = `OnyxPop_${new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14)}.${out.ext}`;
    toast(await saveBlob(out.blob, name, out.type));
  } catch (e) { console.error(e); toast('Export failed: ' + (e.message || e)); }
  exporting = false; busy(null);
}

async function enhance(token) {
  const c = current; if (!c) return;
  const { canvas: img, L } = c;
  if (L.holeRatio < 0.002) { enhanceMsg = ''; return; }
  try {
    enhanceMsg = 'Filling hidden areas…';
    const t0 = performance.now();
    const filled = await inpainter.fill(img, L.hole, L.w, L.h);
    if (token !== photoToken) return;
    const bgCanvas = compositeFill(img, filled, L.holeSoft, L.w, L.h);
    photo.setLayers(img, bgCanvas, { fgD: toTex(L.fgD, L.w, L.h), bgD: toTex(L.bgD, L.w, L.h), alpha: toTex(L.alpha, L.w, L.h) }, renderer);
    photo.setLut(depthLUT([L.plainD]));
    photo.layout(SCREEN.W, SCREEN.H, S);
    enhanceMsg = '';
    toast(`Layers ready${S.showStats ? ' in ' + ((performance.now() - t0) / 1000).toFixed(1) + ' s' : ''} — lean to look around`);
  } catch (e) {
    enhanceMsg = '';
    if (String(e && e.message) === 'cancelled' || token !== photoToken) return;
    console.error(e); toast('Layer fill failed: ' + (e && e.message ? e.message : e));
  }
}

async function loadSample() {
  busy('Loading sample…');
  try {
    const bmp = await loadBitmap('./samples/sample.jpg');
    const depth = await depthFromImage('./samples/sample_depth.png');
    await showPhoto(toCanvas(bmp), depth);
  } catch (e) { console.error(e); toast('Could not load the sample.'); }
  busy(null);
}

async function loadPhotoFile(file) {
  busy('Opening photo…');
  try {
    const bmp = await loadBitmap(file);
    const img = toCanvas(bmp);
    const depth = await estimator.estimate(img, (s) => busy(s));
    await showPhoto(img, depth);
    if (S.showStats) toast(`Depth in ${(estimator.lastMs / 1000).toFixed(1)} s`);
  } catch (e) { console.error(e); toast('Depth failed: ' + (e && e.message ? e.message : e)); }
  busy(null);
}

// ---------- Videos -------------------------------------------------------------------------------

let convertCancel = false;
async function loadVideoFile(file) {
  convertCancel = false;
  busy('Opening video…', true);
  let v = null;
  try {
    v = await openVideo(file);
    if (v.duration > 30.5) toast('Using the first 30 seconds');
    const depth = await convertVideo(file, v, S.videoQuality, (p, eta) => {
      busy(`Making 3D video… ${Math.round(p * 100)}%` + (eta > 1 ? ` · about ${fmtTime(eta)} left` : ''), true);
    }, () => convertCancel);
    vscene.set(v, depth, videoLut(depth));
    vscene.layout(SCREEN.W, SCREEN.H, S);
    v.currentTime = 0; v.muted = !S.sound; v.loop = true;
    setScene('video');
    await v.play().catch(() => {});
  } catch (e) {
    if (v && vscene.video !== v) { v.pause(); v.removeAttribute('src'); v.load(); }
    if (String(e.message) !== 'cancelled') { console.error(e); toast('Video failed: ' + (e && e.message ? e.message : e)); }
    else toast('Cancelled');
  }
  busy(null);
}
// ---- Native (Android) background conversion: keeps running when you leave the app ----
const jobBar = document.getElementById('jobBar');
let jobPoll = 0;
function showJob(ev) {
  if (!ev) { jobBar.classList.add('hidden'); clearInterval(jobPoll); jobPoll = 0; return; }
  jobBar.classList.remove('hidden');
  const pct = Math.round((ev.p || 0) * 100);
  jobBar.querySelector('.jbText').textContent = ev.stage === 'smoothing' ? 'Finishing 3D video…'
    : `3D video ${pct}%` + (ev.eta > 1 ? ` · ${fmtTime(ev.eta)} left` : '') + ' · runs in background';
  jobBar.querySelector('i').style.width = pct + '%';
  if (!jobPoll) jobPoll = setInterval(() => { let st = null; try { st = JSON.parse(OnyxNative.videoStatus()); } catch {} if (st) showJob(st); else if (!jobBar.dataset.queued) showJob(null); }, 2000);
}
async function playNative(id) {
  busy('Opening 3D video…');
  try {
    const { video, depth } = await openNativeVideo(id);
    if (vscene.video && vscene.video !== video) vscene.clear();
    vscene.set(video, depth, videoLut(depth)); vscene.layout(SCREEN.W, SCREEN.H, S);
    video.muted = !S.sound; video.currentTime = 0;
    vscene.mesh && setScene('video');
    await video.play().catch(() => {});
  } catch (e) { console.error(e); toast(String(e.message || e)); }
  busy(null);
}
window.onyxNative = (ev) => {
  if (typeof ev === 'string') ev = JSON.parse(ev);
  if (ev.type === 'queued') { jobBar.dataset.queued = '1'; showJob({ p: 0 }); toast('Converting in the background — you can leave the app'); }
  else if (ev.type === 'progress') { delete jobBar.dataset.queued; showJob(ev); }
  else if (ev.type === 'done') { delete jobBar.dataset.queued; showJob(null); renderVideoList(); if (!document.hidden) playNative(ev.id); }
  else if (ev.type === 'error') { delete jobBar.dataset.queued; showJob(null); toast('Video failed: ' + ev.message); }
  else if (ev.type === 'cancelled') { delete jobBar.dataset.queued; showJob(null); toast('Conversion cancelled'); }
  else if (ev.type === 'open') playNative(ev.id);
};
function renderVideoList() {
  const host = document.getElementById('videoList'); if (!host) return;
  host.innerHTML = '';
  if (!NATIVE) return;
  let list = []; try { list = JSON.parse(OnyxNative.listVideos()); } catch {}
  for (const m of list.slice(0, 12)) {
    const row = document.createElement('div'); row.className = 'vrow';
    const b = document.createElement('button'); b.className = 'vopen';
    b.textContent = `${m.name} · ${Math.round(m.duration)} s · ${QUALITY[m.quality] ? QUALITY[m.quality].label : ''}`;
    b.onclick = () => { panel.classList.add('hidden'); playNative(m.id); };
    const x = document.createElement('button'); x.className = 'vdel'; x.textContent = '✕';
    x.onclick = () => { if (vscene.video && vscene.video.src.endsWith(m.id)) { vscene.clear(); setScene('room'); } OnyxNative.deleteVideo(m.id); renderVideoList(); };
    row.append(b, x); host.appendChild(row);
  }
}
document.getElementById('jobCancel').addEventListener('click', () => { try { OnyxNative.cancelVideo(); } catch {} });

function videoLut(depth) {
  const pick = []; const step = Math.max(1, Math.floor(depth.n / 12));
  for (let i = 0; i < depth.n; i += step) pick.push(depth.frames[i]);
  return depthLUT(pick, THREE.DataUtils.fromHalfFloat);
}
const fmtTime = (s) => s >= 90 ? Math.round(s / 60) + ' min' : Math.round(s) + ' s';
const videoInput = document.getElementById('videoFile');
videoInput.addEventListener('change', () => { const f = videoInput.files && videoInput.files[0]; if (f) loadVideoFile(f); videoInput.value = ''; });

const fileInput = document.getElementById('file');
fileInput.addEventListener('change', () => { const f = fileInput.files && fileInput.files[0]; if (f) loadPhotoFile(f); fileInput.value = ''; });

function setScene(v) {
  if (v === 'video' && !vscene.mesh) { S.scene = v; syncUI(); renderVideoList(); return; }   // wait for a video to be chosen
  const was = S.scene;
  S.scene = v; save(); syncUI();
  room.group.visible = v === 'room';
  photo.group.visible = v === 'photo' || v === 'pop';
  if (v === 'pop' && was !== 'pop') {
    if (current && current.prepared && current.canvas) { if (!current.P) runPop(++photoToken); else { applyPopParams(); popT0 = performance.now(); } }
    else loadSample();
  } else if (v === 'photo' && was === 'pop') {
    photo.setPop(null);
    if (current && current.prepared) showPhoto(current.canvas, null).catch(() => {});
  }
  vscene.group.visible = v === 'video';
  if (vscene.video) { if (v === 'video') vscene.video.play().catch(() => {}); else vscene.video.pause(); }
  if (v === 'photo' && !photo.mesh) loadSample();
}

// ---------- UI -----------------------------------------------------------------------------------

const $ = (id) => document.getElementById(id);
const panel = $('panel');
const SLIDERS = [
  { k: 'depth', label: 'Depth', min: 10, max: 400, step: 1, fmt: (v) => v + ' mm', photo: true },
  { k: 'pop', label: 'Pop-out', min: 0, max: 0.9, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', photo: true },
  { k: 'eq', label: 'Depth contrast', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', photo: true },
  { k: 'relight', label: 'Relight', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', photo: true },
  { k: 'boost', label: 'Parallax boost', min: 1, max: 3, step: 0.05, fmt: (v) => v.toFixed(2) + '×' },
  { k: 'smoothing', label: 'Smoothing', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', after: () => tracker.applySmoothing() },
  { k: 'zoom', label: 'Zoom (pinch)', min: -300, max: 190, step: 1, fmt: (v) => (v > 0 ? '+' : '') + Math.round(v) + ' mm' },
];
const LOOP_SLIDERS = [
  { k: 'loopSpeed', label: 'Loop speed', min: 0.25, max: 2.5, step: 0.05, fmt: (v) => v.toFixed(2) + '×' },
  { k: 'loopSmooth', label: 'Loop smoothness', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', after: () => loop.refit(S.loopSmooth) },
  { k: 'loopAmp', label: 'Preset sway size', min: 10, max: 160, step: 1, fmt: (v) => v + ' mm' },
  { k: 'loopZoom', label: 'Preset zoom depth', min: 10, max: 180, step: 1, fmt: (v) => v + ' mm' },
];
const ADV = [
  { k: 'fov', label: 'Front camera FOV', min: 55, max: 110, step: 1, fmt: (v) => v + '°' },
  { k: 'ipd', label: 'Eye spacing', min: 52, max: 76, step: 1, fmt: (v) => v + ' mm' },
  { k: 'camOffset', label: 'Camera above centre', min: 0, max: 100, step: 1, fmt: (v) => v + ' mm' },
  { k: 'viewDist', label: 'Home distance', min: 150, max: 700, step: 5, fmt: (v) => (v / 10).toFixed(0) + ' cm' },
  { k: 'predict', label: 'Motion prediction', min: 0, max: 2, step: 0.05, fmt: (v) => Math.round(v * 100) + '%' },
  { k: 'camLatency', label: 'Camera delay', min: 0, max: 150, step: 5, fmt: (v) => v + ' ms' },
];
const TOGGLES = [
  { k: 'fit', label: 'Fill screen', on: () => S.fit === 'fill', flip: () => { S.fit = S.fit === 'fill' ? 'fit' : 'fill'; if (photo.mesh) photo.layout(SCREEN.W, SCREEN.H, S); } },
  { k: 'layers', label: 'AI fill behind', on: () => S.layers, flip: () => { S.layers = !S.layers; if (S.layers && current && !photo.layered) enhance(photoToken); } },
  { k: 'frame', label: 'Window frame', on: () => S.frame, flip: () => { S.frame = !S.frame; } },
  { k: 'sound', label: 'Video sound', on: () => S.sound, flip: () => { S.sound = !S.sound; if (vscene.video) vscene.video.muted = !S.sound; } },
  { k: 'showCam', label: 'Camera preview', on: () => S.showCam, flip: () => { S.showCam = !S.showCam; } },
  { k: 'showStats', label: 'Stats', on: () => S.showStats, flip: () => { S.showStats = !S.showStats; } },
];
const ADV_TOGGLES = [
  { k: 'gyroAssist', label: 'Gyro assist', on: () => S.gyroAssist, flip: () => { S.gyroAssist = !S.gyroAssist; } },
  { k: 'invertX', label: 'Invert X', on: () => S.invertX, flip: () => { S.invertX = !S.invertX; } },
  { k: 'invertY', label: 'Invert Y', on: () => S.invertY, flip: () => { S.invertY = !S.invertY; } },
];

function buildSliders(host, list) {
  for (const s of list) {
    const wrap = document.createElement('div'); wrap.className = 'slider'; if (s.photo) wrap.dataset.photo = '1';
    wrap.innerHTML = `<div class="top"><span>${s.label}</span><span></span></div><input type="range" min="${s.min}" max="${s.max}" step="${s.step}">`;
    const inp = wrap.querySelector('input'), val = wrap.querySelector('.top span:last-child');
    inp.value = S[s.k]; val.textContent = s.fmt(S[s.k]);
    inp.addEventListener('input', () => { S[s.k] = parseFloat(inp.value); val.textContent = s.fmt(S[s.k]); s.after && s.after(); save(); });
    s.sync = () => { inp.value = S[s.k]; val.textContent = s.fmt(S[s.k]); };
    host.appendChild(wrap);
  }
}
function buildToggles(host, list) {
  for (const t of list) {
    const b = document.createElement('button'); b.className = 'toggle'; b.textContent = t.label;
    b.addEventListener('click', () => { t.flip(); save(); syncUI(); });
    t.el = b; host.appendChild(b);
  }
}
buildSliders($('sliders'), SLIDERS); buildSliders($('advSliders'), ADV); buildSliders($('loopSliders'), LOOP_SLIDERS);
const POP_SLIDERS = [{ k: 'popStrength', label: 'Pop strength', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', after: () => applyPopParams() }];
buildSliders($('popSliders'), POP_SLIDERS);
buildToggles($('toggles'), TOGGLES); buildToggles($('advToggles'), ADV_TOGGLES);

function syncUI() {
  for (const b of $('segScene').children) b.classList.toggle('on', b.dataset.v === S.scene);
  for (const b of $('segTrack').children) b.classList.toggle('on', b.dataset.v === S.track);
  $('photoBtns').style.display = S.scene === 'photo' || S.scene === 'pop' ? 'flex' : 'none';
  $('popCtl').style.display = S.scene === 'pop' ? '' : 'none';
  for (const b of $('segPopStyle').children) b.classList.toggle('on', b.dataset.v === S.popStyle);
  $('popFrameBtn').classList.toggle('on', S.popFrame);
  $('videoBtns').style.display = S.scene === 'video' ? '' : 'none';
  for (const b of $('segQuality').children) b.classList.toggle('on', b.dataset.v === S.videoQuality);
  for (const el of document.querySelectorAll('[data-photo]')) el.style.display = S.scene === 'photo' || S.scene === 'video' ? '' : 'none';
  for (const t of [...TOGGLES, ...ADV_TOGGLES]) t.el.classList.toggle('on', t.on());
  for (const s of [...SLIDERS, ...ADV, ...LOOP_SLIDERS, ...POP_SLIDERS]) s.sync && s.sync();
  const rb = $('recBtn'); rb.className = loop.state; rb.querySelector('span').textContent = loop.state === 'rec' ? 'Stop' : loop.state === 'play' ? 'Live' : 'Rec';
  $('playSaved').disabled = !(loop.curve && loop.curve.kind === 'recorded');
  $('cam').classList.toggle('show', S.showCam && S.track === 'face');
  $('stats').style.display = S.showStats ? '' : 'none';
  $('frameFx').classList.toggle('show', S.frame);
}

$('segScene').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) setScene(v); });
$('segTrack').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) setTrack(v); });
$('pickBtn').addEventListener('click', () => fileInput.click());
$('segPopStyle').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) { S.popStyle = v; save(); syncUI(); popT0 = performance.now(); } });
$('popFrameBtn').addEventListener('click', () => { S.popFrame = !S.popFrame; save(); syncUI(); applyPopParams(); });
$('exportMp4').addEventListener('click', () => doExport('mp4'));
$('exportGif').addEventListener('click', () => doExport('gif'));
$('pickVideoBtn').addEventListener('click', () => {
  if (NATIVE) { panel.classList.add('hidden'); OnyxNative.pickVideo(S.videoQuality); } else videoInput.click();
});
$('segQuality').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) { S.videoQuality = v; save(); syncUI(); } });
$('busyCancel').addEventListener('click', () => { convertCancel = true; });
$('sampleBtn').addEventListener('click', loadSample);
$('recenterBtn').addEventListener('click', () => { tracker.recenter(); save(); syncUI(); toast('Recentered'); });
$('closeBtn').addEventListener('click', () => panel.classList.add('hidden'));
$('menuBtn').addEventListener('click', () => panel.classList.toggle('hidden'));
$('recBtn').addEventListener('click', recTap);
$('loopBtns').addEventListener('click', (e) => {
  const v = e.target.dataset.v; if (!v) return;
  if (v === 'saved') { loop.load(); if (loop.curve) { loop.play(performance.now()); panel.classList.add('hidden'); } }
  else playPreset(v);
  syncUI();
});

// Android back button: close the menu first.
window.onyxBack = () => { if (!panel.classList.contains('hidden')) { panel.classList.add('hidden'); return true; } return false; };

let toastTimer = 0;
function toast(msg) { const t = $('toast'); t.textContent = msg; t.classList.remove('hidden'); clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add('hidden'), 2600); }
function busy(msg, cancellable = false) {
  const b = $('busy');
  if (msg) { $('busyText').textContent = msg; $('busyCancel').style.display = cancellable ? '' : 'none'; b.classList.remove('hidden'); }
  else b.classList.add('hidden');
}

// ---------- Main loop ----------------------------------------------------------------------------

const dot = $('dot'), statusEl = $('status'), statsEl = $('stats');
let frames = 0, fpsT = performance.now(), fps = 0;

function frame(now) {
  if (exporting) { requestAnimationFrame(frame); return; }   // GIF export drives the renderer itself
  if (S.scene === 'pop' && current && current.P) {
    tracker.update(now, SCREEN);
    renderPopAt((now - popT0) / 1000);
    frames++;
    if (now - fpsT > 500) { fps = Math.round(frames * 1000 / (now - fpsT)); frames = 0; fpsT = now; statusEl.textContent = 'Pop · auto 3D' + (enhanceMsg ? ' · ' + enhanceMsg : ''); dot.className = 'on'; if (S.showStats) statsEl.textContent = `${fps} fps`; }
    requestAnimationFrame(frame); return;
  }
  const live = tracker.update(now, SCREEN);
  let eye = { x: live.x, y: live.y, z: live.z }, zoom = S.zoom;
  if (loop.state === 'rec') loop.addSample(now, eye, zoom);
  if (loop.state === 'play' && loop.curve) {
    const p = loop.eval(now, S.loopSpeed);
    eye = { x: p.x, y: p.y, z: Math.max(120, p.z) }; zoom = p.zoom;
  }
  // Zoom = move the whole scene toward/away from you, so depth parallax grows/shrinks naturally.
  zoom = Math.max(-300, Math.min(eye.z * 0.55, zoom));
  room.group.position.z = zoom; photo.group.position.z = zoom;
  room.group.updateMatrixWorld(); photo.group.updateMatrixWorld();
  applyOffAxis(eye);
  vscene.group.position.z = zoom; vscene.group.updateMatrixWorld();
  if (room.group.visible) room.update(now);
  if (photo.group.visible) photo.update(S, eye);
  if (vscene.group.visible) vscene.update(S, eye);
  renderer.render(scene, camera);

  frames++;
  if (now - fpsT > 500) {
    fps = Math.round(frames * 1000 / (now - fpsT)); frames = 0; fpsT = now;
    const lp = loop.state === 'rec' ? `● REC ${loop.recSeconds.toFixed(1)} s` : loop.state === 'play' ? `▶ Loop (${loop.curve.kind === 'recorded' ? 'your motion' : loop.curve.kind})` : '';
    statusEl.textContent = (lp || tracker.status) + (enhanceMsg ? ' · ' + enhanceMsg : '');
    if (loop.state === 'rec') $('recBtn').querySelector('span').textContent = loop.recSeconds.toFixed(0) + 's';
    dot.className = tracker.tracked ? 'on' : (S.track === 'face' ? 'warn' : '');
    if (S.showStats) statsEl.textContent = `${fps} fps · eye ${eye.x.toFixed(0)}, ${eye.y.toFixed(0)}, ${eye.z.toFixed(0)} mm · screen ${SCREEN.W.toFixed(0)}×${SCREEN.H.toFixed(0)} mm`;
  }
  requestAnimationFrame(frame);
}

// ---------- Start --------------------------------------------------------------------------------

// Test hook (used by automated checks; harmless on the phone).
window.__onyx = { S, tracker, loop, vscene, loadVideoFile, playNative, NATIVE, doExport, popState, cur: () => current, recTap, playPreset, setScene, setTrack, loadSample, loadPhotoFile, estimator, inpainter, photo, room, SCREEN: () => SCREEN, enh: () => enhanceMsg };

resize();
syncUI();
// Always open on the 3D room: reopening the last photo would reload the big fill model at every launch.
setScene('room');
if (NATIVE) {
  renderVideoList();
  try { const st = JSON.parse(OnyxNative.videoStatus()); if (st) showJob(st); } catch {}
  try { const lv = OnyxNative.takeLaunchVideo(); if (lv) playNative(lv); } catch {}
}
requestAnimationFrame(frame);
setTrack(S.track);
