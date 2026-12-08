// Onyx Depth — glasses-free 3D on a phone screen using head-tracked motion parallax.
// The screen is treated as a real window: every frame we render from where your eyes
// actually are (off-axis projection), so near things slide past far things as you move.

import * as THREE from './lib/three.module.js';
import { HeadTracker } from './tracking.js';
import { DepthEstimator, depthFromImage, processDepth, loadBitmap, toCanvas } from './depth.js';
import { RoomScene, PhotoScene } from './scenes.js';

// ---------- Settings --------------------------------------------------------------------------

const DEFAULTS = {
  scene: 'room', track: 'face',
  depth: 90, pop: 0.35, boost: 1.0, smoothing: 0.45, predict: 1.0,
  fit: 'fill', showCam: false, showStats: false,
  viewDist: 350, fov: 84, ipd: 63, camOffset: 72, invertX: false, invertY: false,
};
const S = Object.assign({}, DEFAULTS, readStore());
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

const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera();
camera.matrixAutoUpdate = true;

const room = new RoomScene();
const photo = new PhotoScene();
scene.add(room.group, photo.group);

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
}
window.addEventListener('resize', resize);

// ---------- Tracking ----------------------------------------------------------------------------

const tracker = new HeadTracker(S);

async function setTrack(mode) {
  S.track = mode; save(); syncUI();
  try { await tracker.setMode(mode); }
  catch (e) {
    toast('Face tracking needs the camera — switched to Tilt.');
    S.track = 'tilt'; save(); syncUI(); await tracker.setMode('tilt');
  }
}

// Touch mode: drag to move a virtual eye.
let drag = null;
canvas.addEventListener('pointerdown', (e) => { if (S.track !== 'touch') return; drag = { x: e.clientX, y: e.clientY, ox: tracker.touch.x, oy: tracker.touch.y }; tracker.touch.active = true; });
window.addEventListener('pointermove', (e) => {
  if (!drag) return;
  const k = 300 / Math.min(innerWidth, innerHeight);
  tracker.touch.x = drag.ox + (e.clientX - drag.x) * k;
  tracker.touch.y = drag.oy - (e.clientY - drag.y) * k;
});
window.addEventListener('pointerup', () => { drag = null; tracker.touch.active = false; });

// ---------- Photos ------------------------------------------------------------------------------

const estimator = new DepthEstimator();

async function showPhoto(canvasImg, depthRaw) {
  const d = processDepth(depthRaw, { dilate: 3, blur: 2 });
  photo.setPhoto(canvasImg, d, renderer);
  photo.layout(SCREEN.W, SCREEN.H, S);
  setScene('photo');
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

const fileInput = document.getElementById('file');
fileInput.addEventListener('change', () => { const f = fileInput.files && fileInput.files[0]; if (f) loadPhotoFile(f); fileInput.value = ''; });

function setScene(v) {
  S.scene = v; save(); syncUI();
  room.group.visible = v === 'room';
  photo.group.visible = v === 'photo';
  if (v === 'photo' && !photo.mesh) loadSample();
}

// ---------- UI -----------------------------------------------------------------------------------

const $ = (id) => document.getElementById(id);
const panel = $('panel');
const SLIDERS = [
  { k: 'depth', label: 'Depth', min: 10, max: 260, step: 1, fmt: (v) => v + ' mm', photo: true },
  { k: 'pop', label: 'Pop-out', min: 0, max: 0.9, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', photo: true },
  { k: 'boost', label: 'Parallax boost', min: 1, max: 3, step: 0.05, fmt: (v) => v.toFixed(2) + '×' },
  { k: 'smoothing', label: 'Smoothing', min: 0, max: 1, step: 0.01, fmt: (v) => Math.round(v * 100) + '%', after: () => tracker.applySmoothing() },
];
const ADV = [
  { k: 'fov', label: 'Front camera FOV', min: 55, max: 110, step: 1, fmt: (v) => v + '°' },
  { k: 'ipd', label: 'Eye spacing', min: 52, max: 76, step: 1, fmt: (v) => v + ' mm' },
  { k: 'camOffset', label: 'Camera above centre', min: 0, max: 100, step: 1, fmt: (v) => v + ' mm' },
  { k: 'viewDist', label: 'Home distance', min: 150, max: 700, step: 5, fmt: (v) => (v / 10).toFixed(0) + ' cm' },
  { k: 'predict', label: 'Latency compensation', min: 0, max: 2, step: 0.05, fmt: (v) => Math.round(v * 100) + '%' },
];
const TOGGLES = [
  { k: 'fit', label: 'Fill screen', on: () => S.fit === 'fill', flip: () => { S.fit = S.fit === 'fill' ? 'fit' : 'fill'; if (photo.mesh) photo.layout(SCREEN.W, SCREEN.H, S); } },
  { k: 'showCam', label: 'Camera preview', on: () => S.showCam, flip: () => { S.showCam = !S.showCam; } },
  { k: 'showStats', label: 'Stats', on: () => S.showStats, flip: () => { S.showStats = !S.showStats; } },
];
const ADV_TOGGLES = [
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
buildSliders($('sliders'), SLIDERS); buildSliders($('advSliders'), ADV);
buildToggles($('toggles'), TOGGLES); buildToggles($('advToggles'), ADV_TOGGLES);

function syncUI() {
  for (const b of $('segScene').children) b.classList.toggle('on', b.dataset.v === S.scene);
  for (const b of $('segTrack').children) b.classList.toggle('on', b.dataset.v === S.track);
  $('photoBtns').style.display = S.scene === 'photo' ? 'flex' : 'none';
  for (const el of document.querySelectorAll('[data-photo]')) el.style.display = S.scene === 'photo' ? '' : 'none';
  for (const t of [...TOGGLES, ...ADV_TOGGLES]) t.el.classList.toggle('on', t.on());
  for (const s of [...SLIDERS, ...ADV]) s.sync && s.sync();
  $('cam').classList.toggle('show', S.showCam && S.track === 'face');
  $('stats').style.display = S.showStats ? '' : 'none';
}

$('segScene').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) setScene(v); });
$('segTrack').addEventListener('click', (e) => { const v = e.target.dataset.v; if (v) setTrack(v); });
$('pickBtn').addEventListener('click', () => fileInput.click());
$('sampleBtn').addEventListener('click', loadSample);
$('recenterBtn').addEventListener('click', () => { tracker.recenter(); save(); syncUI(); toast('Recentered'); });
$('closeBtn').addEventListener('click', () => panel.classList.add('hidden'));
$('menuBtn').addEventListener('click', () => panel.classList.toggle('hidden'));

// Android back button: close the menu first.
window.onyxBack = () => { if (!panel.classList.contains('hidden')) { panel.classList.add('hidden'); return true; } return false; };

let toastTimer = 0;
function toast(msg) { const t = $('toast'); t.textContent = msg; t.classList.remove('hidden'); clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add('hidden'), 2600); }
function busy(msg) { const b = $('busy'); if (msg) { $('busyText').textContent = msg; b.classList.remove('hidden'); } else b.classList.add('hidden'); }

// ---------- Main loop ----------------------------------------------------------------------------

const dot = $('dot'), statusEl = $('status'), statsEl = $('stats');
let frames = 0, fpsT = performance.now(), fps = 0;

function frame(now) {
  const eye = tracker.update(now, SCREEN);
  applyOffAxis(eye);
  if (room.group.visible) room.update(now);
  if (photo.group.visible) photo.update(S);
  renderer.render(scene, camera);

  frames++;
  if (now - fpsT > 500) {
    fps = Math.round(frames * 1000 / (now - fpsT)); frames = 0; fpsT = now;
    statusEl.textContent = tracker.status;
    dot.className = tracker.tracked ? 'on' : (S.track === 'face' ? 'warn' : '');
    if (S.showStats) statsEl.textContent = `${fps} fps · eye ${eye.x.toFixed(0)}, ${eye.y.toFixed(0)}, ${eye.z.toFixed(0)} mm · screen ${SCREEN.W.toFixed(0)}×${SCREEN.H.toFixed(0)} mm`;
  }
  requestAnimationFrame(frame);
}

// ---------- Start --------------------------------------------------------------------------------

// Test hook (used by automated checks; harmless on the phone).
window.__onyx = { S, tracker, setScene, setTrack, loadSample, loadPhotoFile, estimator, photo, room, SCREEN: () => SCREEN };

resize();
syncUI();
setScene(S.scene);
requestAnimationFrame(frame);
setTrack(S.track);
