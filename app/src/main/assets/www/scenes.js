// The two things the app can show: a 3D "room" behind the glass, and a photo turned into a depth mesh.
// All units are millimetres. The screen is the rectangle W×H at z = 0.

import * as THREE from './lib/three.module.js';

// ---------- Room ----------------------------------------------------------------------------

const gridVS = `
varying vec2 vUv; varying vec3 vW;
void main(){ vUv = uv; vec4 w = modelMatrix * vec4(position,1.0); vW = w.xyz; gl_Position = projectionMatrix * viewMatrix * w; }`;
const gridFS = `
uniform vec2 uSize; uniform float uSpacing; uniform float uDepth; uniform vec3 uColA; uniform vec3 uColB;
varying vec2 vUv; varying vec3 vW;
void main(){
  vec2 p = vUv * uSize / uSpacing;
  vec2 g = abs(fract(p - 0.5) - 0.5) / fwidth(p);
  float line = 1.0 - min(min(g.x, g.y), 1.0);
  float t = clamp(-vW.z / uDepth, 0.0, 1.0);
  vec3 col = mix(uColA, uColB, t);
  float glow = mix(0.95, 0.35, t);
  vec3 base = vec3(0.012, 0.012, 0.02) + col * 0.035 * (1.0 - t);
  gl_FragColor = vec4(base + col * line * glow, 1.0);
  #include <colorspace_fragment>
}`;

export class RoomScene {
  constructor() { this.group = new THREE.Group(); this.objects = []; }

  build(W, H) {
    this.dispose();
    const D = 260;   // how far the room goes back behind the glass
    this.D = D;
    const colA = new THREE.Color(0x2ee6ff), colB = new THREE.Color(0x8b6cff);
    const wall = (w, h, pos, rot, spacing = 20) => {
      const m = new THREE.ShaderMaterial({
        vertexShader: gridVS, fragmentShader: gridFS, side: THREE.DoubleSide,
        uniforms: { uSize: { value: new THREE.Vector2(w, h) }, uSpacing: { value: spacing }, uDepth: { value: D },
                    uColA: { value: colA }, uColB: { value: colB } },
      });
      const mesh = new THREE.Mesh(new THREE.PlaneGeometry(w, h), m);
      mesh.position.copy(pos); mesh.rotation.set(rot[0], rot[1], rot[2]);
      this.group.add(mesh);
    };
    wall(W, H, new THREE.Vector3(0, 0, -D), [0, 0, 0]);                              // back
    wall(D, H, new THREE.Vector3(-W / 2, 0, -D / 2), [0, Math.PI / 2, 0]);          // left
    wall(D, H, new THREE.Vector3(W / 2, 0, -D / 2), [0, -Math.PI / 2, 0]);          // right
    wall(W, D, new THREE.Vector3(0, -H / 2, -D / 2), [-Math.PI / 2, 0, 0]);         // floor
    wall(W, D, new THREE.Vector3(0, H / 2, -D / 2), [Math.PI / 2, 0, 0]);           // ceiling

    this.group.add(new THREE.AmbientLight(0xffffff, 0.35));
    const key = new THREE.DirectionalLight(0xffffff, 2.2); key.position.set(70, 160, 260);
    key.target.position.set(0, 0, -D * 0.5); this.group.add(key, key.target);
    key.castShadow = true; key.shadow.mapSize.set(1024, 1024); key.shadow.bias = -0.0008; key.shadow.radius = 4;
    Object.assign(key.shadow.camera, { left: -W, right: W, top: H, bottom: -H, near: 10, far: 900 });
    // Soft shadows on the floor and back wall give strong depth cues.
    const shade = new THREE.ShadowMaterial({ opacity: 0.55, color: 0x000000 });
    const sf = new THREE.Mesh(new THREE.PlaneGeometry(W, D), shade); sf.rotation.x = -Math.PI / 2; sf.position.set(0, -H / 2 + 0.3, -D / 2); sf.receiveShadow = true;
    const sb = new THREE.Mesh(new THREE.PlaneGeometry(W, H), shade); sb.position.set(0, 0, -D + 0.3); sb.receiveShadow = true;
    this.group.add(sf, sb);
    const rim = new THREE.DirectionalLight(0x8b6cff, 1.6); rim.position.set(-120, -60, -200); this.group.add(rim);
    const fill = new THREE.PointLight(0x2ee6ff, 3, 0, 0); fill.position.set(0, -H * 0.3, -60); this.group.add(fill);

    const mat = (c, e = 0) => new THREE.MeshStandardMaterial({ color: c, metalness: 0.35, roughness: 0.25, emissive: c, emissiveIntensity: e });
    const add = (geo, m, x, y, z, spin = 0, bob = 0) => {
      const o = new THREE.Mesh(geo, m); o.position.set(x, y, z); o.castShadow = true;
      o.userData = { base: o.position.clone(), spin, bob, phase: Math.random() * 6.28 };
      this.group.add(o); this.objects.push(o); return o;
    };
    const s = Math.min(W, H);
    // Deep in the room
    add(new THREE.TorusKnotGeometry(s * 0.16, s * 0.05, 160, 24), mat(0x8b6cff, 0.08), 0, H * 0.12, -D * 0.62, 0.35, 4);
    add(new THREE.SphereGeometry(s * 0.12, 48, 32), mat(0xff3d7f, 0.06), -W * 0.25, -H * 0.28, -D * 0.85, 0, 6);
    add(new THREE.BoxGeometry(s * 0.16, s * 0.16, s * 0.16), mat(0x2ee6ff, 0.06), W * 0.24, -H * 0.3, -D * 0.4, 0.5, 3);
    // Pillars on the floor, receding into the distance
    for (let i = 0; i < 5; i++) {
      const z = -D * (0.15 + i * 0.18), h = 18 + i * 6;
      add(new THREE.CylinderGeometry(4, 4, h, 24), mat(0xe9e9f1, 0.02), -W * 0.36, -H / 2 + h / 2, z);
      add(new THREE.CylinderGeometry(4, 4, h, 24), mat(0xe9e9f1, 0.02), W * 0.36, -H / 2 + h / 2, z);
    }
    // Popping OUT of the screen, toward you
    add(new THREE.SphereGeometry(s * 0.09, 48, 32), mat(0xffb02e, 0.12), -W * 0.12, -H * 0.02, 32, 0, 5);
    add(new THREE.IcosahedronGeometry(s * 0.075, 0), mat(0x2ee6ff, 0.15), W * 0.14, H * 0.22, 22, 0.8, 4);
    add(new THREE.TorusGeometry(s * 0.08, s * 0.022, 24, 64), mat(0xff3d7f, 0.12), W * 0.1, -H * 0.24, 40, 0.6, 3);
  }

  update(t) {
    for (const o of this.objects) {
      const u = o.userData;
      if (u.spin) { o.rotation.y = t * 0.0006 * u.spin * 1.7; o.rotation.x = t * 0.0004 * u.spin; }
      if (u.bob) o.position.y = u.base.y + Math.sin(t * 0.0012 + u.phase) * u.bob;
    }
  }

  dispose() {
    this.group.traverse((o) => { if (o.geometry) o.geometry.dispose(); if (o.material) o.material.dispose(); if (o.shadow && o.shadow.map) o.shadow.map.dispose(); });
    this.group.clear(); this.objects = [];
  }
}

// ---------- Photo -> layered depth mesh -------------------------------------------------------
// Two meshes: a background layer (with the hidden area AI-filled) and a foreground edge layer
// that is cut out along the subject's outline. Leaning reveals real background, not smears.

const photoVS = `
uniform sampler2D uDepth; uniform sampler2D uDepth2; uniform float uMix;
uniform sampler2D uLut; uniform float uEq;
uniform vec4 uRect; uniform float uRange; uniform float uPop; uniform vec3 uE0; uniform float uZBias;
uniform vec3 uEye;
varying vec2 vUv; varying float vD; varying vec3 vP; varying vec2 vScreen;
void main(){
  vUv = uv;
  float d0 = mix(texture2D(uDepth, uv).r, texture2D(uDepth2, uv).r, uMix);   // 0 = far, 1 = near
  // Depth contrast: per-image curve that spreads depths out so the subject separates from the background.
  float d = mix(d0, texture2D(uLut, vec2(d0 * 0.99609 + 0.00195, 0.5)).r, uEq);
  vD = d;
  float z = uRange * (d - (1.0 - uPop)) + uZBias;
  vec2 S = uRect.xy + (uv - 0.5) * uRect.zw;   // where this pixel sits on the screen
  float t = (uE0.z - z) / uE0.z;               // keep the photo untouched from the home eye position
  vec3 P = vec3(uE0.xy + (S - uE0.xy) * t, z);
  vec4 W = modelMatrix * vec4(P, 1.0);         // includes zoom (scene moved toward/away from you)
  vP = W.xyz;
  // Where the line from the eye to this point crosses the glass (z = 0): used for the frame.
  float tz = uEye.z / max(1.0, uEye.z - W.z);
  vScreen = uEye.xy + (W.xy - uEye.xy) * tz;
  gl_Position = projectionMatrix * viewMatrix * W;
}`;
const photoFS = `
uniform sampler2D uPhoto; uniform sampler2D uDepth; uniform sampler2D uDepth2; uniform float uMix; uniform sampler2D uAlpha;
uniform sampler2D uLut; uniform float uEq;
float D(vec2 p){ float d0 = mix(texture2D(uDepth, p).r, texture2D(uDepth2, p).r, uMix); return mix(d0, texture2D(uLut, vec2(d0 * 0.99609 + 0.00195, 0.5)).r, uEq); }
uniform float uEdgeShade; uniform float uUseAlpha; uniform vec2 uTexel; uniform vec4 uRect; uniform float uRange;
uniform vec3 uEye; uniform float uRelight; uniform float uShine; uniform float uSrgbIn;
uniform float uFrameOn; uniform vec4 uFrame; uniform float uBreakable; uniform float uPivotD;
uniform float uDof; uniform sampler2D uShadow; uniform float uShadowAmt; uniform vec2 uShadowOff; uniform float uIsBg;
varying vec2 vUv; varying float vD; varying vec3 vP; varying vec2 vScreen;
vec3 srgbToLinear(vec3 c){ return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c)); }
void main(){
  float a = 1.0;
  if (uUseAlpha > 0.5) { a = texture2D(uAlpha, vUv).r; if (a < 0.03) discard; }
  // Frame-break: the background stays inside the frame; the subject (and anything nearer) may cross it.
  if (uFrameOn > 0.5) {
    bool inside = vScreen.x > uFrame.x && vScreen.x < uFrame.z && vScreen.y > uFrame.y && vScreen.y < uFrame.w;
    if (!inside && (uBreakable < 0.5 || vD < uPivotD - 0.035)) discard;
  }
  // Depth cues: things behind the subject get a little softer and darker.
  float far = clamp((uPivotD - vD) / max(uPivotD, 0.05), 0.0, 1.0) * uDof;
  vec4 c = texture2D(uPhoto, vUv, far * 2.6);
  // Video frames arrive still sRGB-encoded (three.js only decodes them in its built-in materials).
  if (uSrgbIn > 0.5) c.rgb = srgbToLinear(c.rgb);
  c.rgb *= 1.0 - 0.28 * far;
  // Soft shadow of the subject cast onto the background.
  if (uIsBg > 0.5 && uShadowAmt > 0.0) c.rgb *= 1.0 - uShadowAmt * texture2D(uShadow, vUv + uShadowOff).r;
  // Surface normal from the depth map -> light it, so shape reads as you move.
  vec2 st = uTexel * 2.0;
  float dl = D(vUv - vec2(st.x, 0.0)), dr = D(vUv + vec2(st.x, 0.0));
  float dd = D(vUv - vec2(0.0, st.y)), du = D(vUv + vec2(0.0, st.y));
  vec2 mm = 2.0 * st * uRect.zw;
  vec3 N = normalize(vec3(-(dr - dl) * uRange / mm.x, -(du - dd) * uRange / mm.y, 1.0));
  vec3 L = normalize(vec3(-0.35, 0.55, 0.75));
  vec3 V = normalize(uEye - vP);
  float diff = max(dot(N, L), 0.0);
  float spec = pow(max(dot(N, normalize(L + V)), 0.0), 48.0);
  c.rgb *= mix(1.0, 0.72 + 0.45 * diff, uRelight);
  c.rgb += spec * uShine * 0.35;
  // Contact shading: darken spots that sit behind their surroundings (a strong depth cue).
  vec2 r = uTexel * 7.0; float dc = D(vUv);
  float around = 0.25 * (D(vUv + vec2(r.x, 0.0)) + D(vUv - vec2(r.x, 0.0)) + D(vUv + vec2(0.0, r.y)) + D(vUv - vec2(0.0, r.y)));
  c.rgb *= 1.0 - clamp((around - dc) * 4.0, 0.0, 0.35) * uRelight * 2.0;
  // Shade stretched regions (big depth jumps) so any remaining smears read as shadow.
  float s = smoothstep(0.015, 0.06, fwidth(vD));
  c.rgb *= 1.0 - uEdgeShade * s;
  gl_FragColor = vec4(c.rgb, a);
  #include <colorspace_fragment>
}`;

function makeMat(transparent) {
  const m = makeMat0(transparent); m.uniforms.uShadow.value = identityLut(); return m;
}
function makeMat0(transparent) {
  return new THREE.ShaderMaterial({
    vertexShader: photoVS, fragmentShader: photoFS, transparent, depthWrite: true,
    uniforms: {
      uPhoto: { value: null }, uDepth: { value: null }, uDepth2: { value: null }, uMix: { value: 0 }, uAlpha: { value: null }, uRect: { value: new THREE.Vector4() },
      uRange: { value: 90 }, uPop: { value: 0.35 }, uE0: { value: new THREE.Vector3(0, 0, 350) }, uZBias: { value: 0 },
      uEdgeShade: { value: 0.3 }, uUseAlpha: { value: 0 }, uTexel: { value: new THREE.Vector2(1 / 640, 1 / 640) },
      uEye: { value: new THREE.Vector3(0, 0, 350) }, uRelight: { value: 0.25 }, uShine: { value: 0.15 }, uSrgbIn: { value: 0 },
      uLut: { value: identityLut() }, uEq: { value: 0.6 },
      uFrameOn: { value: 0 }, uFrame: { value: new THREE.Vector4(-1e4, -1e4, 1e4, 1e4) }, uBreakable: { value: transparent ? 1 : 0 },
      uPivotD: { value: 0.5 }, uDof: { value: 0 }, uShadow: { value: null }, uShadowAmt: { value: 0 },
      uShadowOff: { value: new THREE.Vector2(-0.012, 0.014) }, uIsBg: { value: transparent ? 0 : 1 },
    },
  });
}

let _idLut = null;
function identityLut() {
  if (!_idLut) { const a = new Float32Array(256); for (let i = 0; i < 256; i++) a[i] = i / 255; _idLut = dataTex({ data: a, w: 256, h: 1 }); }
  return _idLut;
}
export function lutTex(lut) { return dataTex({ data: lut, w: 256, h: 1 }); }

function dataTex(t) {
  let half = t.data;
  if (!(half instanceof Uint16Array)) { half = new Uint16Array(t.data.length); for (let i = 0; i < half.length; i++) half[i] = THREE.DataUtils.toHalfFloat(t.data[i]); }
  const dt = new THREE.DataTexture(half, t.w, t.h, THREE.RedFormat, THREE.HalfFloatType);
  dt.unpackAlignment = 2; dt.minFilter = THREE.LinearFilter; dt.magFilter = THREE.LinearFilter;
  dt.wrapS = dt.wrapT = THREE.ClampToEdgeWrapping; dt.needsUpdate = true;
  return dt;
}
function photoTex(canvas, renderer) {
  const tex = new THREE.CanvasTexture(canvas);
  tex.colorSpace = THREE.SRGBColorSpace; tex.anisotropy = renderer.capabilities.getMaxAnisotropy();
  tex.generateMipmaps = true; tex.minFilter = THREE.LinearMipmapLinearFilter; tex.wrapS = tex.wrapT = THREE.ClampToEdgeWrapping;
  return tex;
}

export class PhotoScene {
  constructor() {
    this.group = new THREE.Group();
    this.bgMat = makeMat(false);
    this.fgMat = makeMat(true);
    this.geo = null; this.bg = null; this.fg = null; this.aspect = 1; this.layered = false; this.owned = [];
  }
  get mesh() { return this.fg; }

  _reset(aspect) {
    for (const t of this.owned) t.dispose(); this.owned = [];
    if (this.geo) this.geo.dispose();
    this.group.clear();
    this.aspect = aspect;
    const segX = 384, segY = Math.max(2, Math.round(segX / aspect));
    this.geo = new THREE.PlaneGeometry(1, 1, segX, segY);
    this.bg = new THREE.Mesh(this.geo, this.bgMat); this.bg.frustumCulled = false; this.bg.renderOrder = 0;
    this.fg = new THREE.Mesh(this.geo, this.fgMat); this.fg.frustumCulled = false; this.fg.renderOrder = 1;
    this.group.add(this.bg, this.fg);
    if (this.ring) this.group.add(this.ring);
  }
  _own(t) { this.owned.push(t); return t; }

  // Quick single-layer view (shown right away while the layers are being built).
  setLut(lut) {
    if (this.lut) this.lut.dispose();
    this.lutArr = lut || null;
    this.lut = lut ? lutTex(lut) : null;
    for (const m of [this.fgMat, this.bgMat]) m.uniforms.uLut.value = this.lut || identityLut();
  }

  setSimple(canvas, depthTex, renderer) {
    this._reset(canvas.width / canvas.height);
    const u = this.fgMat.uniforms, p = this._own(photoTex(canvas, renderer)), d = this._own(dataTex(depthTex));
    u.uPhoto.value = p; u.uDepth.value = d; u.uDepth2.value = d; u.uMix.value = 0; u.uUseAlpha.value = 0; u.uAlpha.value = null;
    u.uTexel.value.set(1 / depthTex.w, 1 / depthTex.h);
    this.bg.visible = false; this.layered = false;
  }

  // Full layered view.
  setLayers(fgCanvas, bgCanvas, L, renderer) {
    this._reset(fgCanvas.width / fgCanvas.height);
    const fu = this.fgMat.uniforms, bu = this.bgMat.uniforms;
    const fgT = this._own(photoTex(fgCanvas, renderer)), bgT = this._own(photoTex(bgCanvas, renderer));
    const fgD = this._own(dataTex(L.fgD)), bgD = this._own(dataTex(L.bgD)), al = this._own(dataTex(L.alpha));
    fu.uPhoto.value = fgT; fu.uDepth.value = fgD; fu.uDepth2.value = fgD; fu.uMix.value = 0; fu.uAlpha.value = al; fu.uUseAlpha.value = 1; fu.uZBias.value = 0.4;
    bu.uPhoto.value = bgT; bu.uDepth.value = bgD; bu.uDepth2.value = bgD; bu.uMix.value = 0; bu.uUseAlpha.value = 0; bu.uZBias.value = 0;
    fu.uTexel.value.set(1 / L.fgD.w, 1 / L.fgD.h); bu.uTexel.value.set(1 / L.bgD.w, 1 / L.bgD.h);
    this.bg.visible = true; this.layered = true;
  }

  layout(W, H, S) { layoutMats([this.fgMat, this.bgMat], this.aspect, W, H, S); }

  /** Depth value as the renderer sees it (after the depth-contrast curve). */
  remap(d, eq) {
    if (!this.lutArr) return d;
    const f = Math.min(255, Math.max(0, d * 255)), i = Math.floor(f), j = Math.min(255, i + 1), t = f - i;
    const l = this.lutArr[i] * (1 - t) + this.lutArr[j] * t;
    return d + (l - d) * eq;
  }

  /** Pop Mode settings: { frameOn, frame: {x0,y0,x1,y1} (0..1 of image, y down), pivot, dof, shadow, shadowAmt } or null. */
  setPop(p) {
    this.popP = p;
    if (this.shadowTex) { this.shadowTex.dispose(); this.shadowTex = null; }
    if (p && p.shadow) this.shadowTex = dataTex(p.shadow);
    for (const m of [this.fgMat, this.bgMat]) {
      const u = m.uniforms;
      u.uShadow.value = this.shadowTex || identityLut();
      if (!p) { u.uFrameOn.value = 0; u.uDof.value = 0; u.uShadowAmt.value = 0; }
    }
    if (!this.ring) {
      this.ring = new THREE.Group();
      const mat = new THREE.MeshBasicMaterial({ color: 0xf2f2f2 });
      for (let i = 0; i < 4; i++) this.ring.add(new THREE.Mesh(new THREE.PlaneGeometry(1, 1), mat));
      this.group.add(this.ring);
    }
    if (!this.group.children.includes(this.ring)) this.group.add(this.ring);
    this.ring.visible = !!(p && p.frameOn);
  }

  _updatePop(S) {
    const p = this.popP; if (!p) return;
    const r = this.fgMat.uniforms.uRect.value, w = r.z, h = r.w;
    const X = (u) => (u - 0.5) * w, Y = (v) => (0.5 - v) * h;
    const f = p.frame, x0 = X(f.x0), x1 = X(f.x1), y0 = Y(f.y1), y1 = Y(f.y0);
    const pv = this.remap(p.pivot, S.eq);
    for (const m of [this.fgMat, this.bgMat]) {
      const u = m.uniforms;
      u.uFrameOn.value = p.frameOn ? 1 : 0; u.uFrame.value.set(x0, y0, x1, y1);
      u.uPivotD.value = pv; u.uDof.value = p.dof; u.uShadowAmt.value = p.shadowAmt;
    }
    // Frame border: four thin bars at the glass, just behind the subject's plane.
    const t = Math.min(w, h) * 0.022, z = -0.3, bars = this.ring.children;
    const set = (m, cx, cy, sx, sy) => { m.position.set(cx, cy, z); m.scale.set(sx, sy, 1); };
    set(bars[0], (x0 + x1) / 2, y1 + t / 2, x1 - x0 + 2 * t, t);
    set(bars[1], (x0 + x1) / 2, y0 - t / 2, x1 - x0 + 2 * t, t);
    set(bars[2], x0 - t / 2, (y0 + y1) / 2, t, y1 - y0);
    set(bars[3], x1 + t / 2, (y0 + y1) / 2, t, y1 - y0);
  }

  update(S, eye) {
    for (const m of [this.fgMat, this.bgMat]) {
      const u = m.uniforms;
      u.uRange.value = S.depth; u.uPop.value = S.pop; u.uE0.value.set(0, 0, S.viewDist);
      u.uEye.value.set(eye.x, eye.y, eye.z); u.uRelight.value = S.relight; u.uShine.value = S.relight * 0.6;
      u.uEdgeShade.value = this.layered ? 0.15 : 0.3;
      u.uEq.value = S.eq;
    }
    if (this.popP) this._updatePop(S);
  }
}

function layoutMats(mats, a, W, H, S) {
  const sa = W / H;
  let w, h;
  if ((S.fit === 'fill') === (a > sa)) { h = H; w = H * a; } else { w = W; h = W / a; }
  const over = S.fit === 'fill' ? 1.06 : 1.0;   // a little overscan so edges don't show when you lean
  for (const m of mats) m.uniforms.uRect.value.set(0, 0, w * over, h * over);
}

// ---------- Video -> depth mesh (depth blended between keyframes every frame) --------------------

export class VideoScene {
  constructor() {
    this.group = new THREE.Group();
    this.mat = makeMat(false);
    this.mesh = null; this.video = null; this.depth = null; this.aspect = 16 / 9; this.cur = -1;
  }

  set(video, depth, lut) {
    this.clear();
    if (this.lut) this.lut.dispose();
    this.lut = lut ? lutTex(lut) : null;
    this.mat.uniforms.uLut.value = this.lut || identityLut();
    this.video = video; this.depth = depth;
    this.aspect = video.videoWidth / video.videoHeight;
    const vt = new THREE.VideoTexture(video);
    vt.colorSpace = THREE.SRGBColorSpace; vt.minFilter = THREE.LinearFilter; vt.magFilter = THREE.LinearFilter; vt.generateMipmaps = false;
    const mk = (data) => { const t = dataTex({ data: Uint16Array.from(data), w: depth.w, h: depth.h }); return t; };
    this.tA = mk(depth.frames[0]); this.tB = mk(depth.frames[1 % depth.n]);
    const u = this.mat.uniforms;
    u.uPhoto.value = vt; u.uDepth.value = this.tA; u.uDepth2.value = this.tB; u.uMix.value = 0; u.uUseAlpha.value = 0;
    u.uSrgbIn.value = 1;
    u.uTexel.value.set(1 / depth.w, 1 / depth.h);
    const segX = 256, segY = Math.max(2, Math.round(segX / this.aspect));
    this.mesh = new THREE.Mesh(new THREE.PlaneGeometry(1, 1, segX, segY), this.mat);
    this.mesh.frustumCulled = false;
    this.group.add(this.mesh);
    this.vt = vt; this.cur = -1;
  }

  clear() {
    if (this.mesh) { this.group.remove(this.mesh); this.mesh.geometry.dispose(); this.mesh = null; }
    for (const t of [this.vt, this.tA, this.tB]) if (t) t.dispose();
    if (this.video) { this.video.pause(); URL.revokeObjectURL(this.video.src); this.video.removeAttribute('src'); this.video.load(); }
    this.video = null; this.depth = null;
  }

  layout(W, H, S) { if (this.mesh) layoutMats([this.mat], this.aspect, W, H, S); }

  update(S, eye) {
    if (!this.mesh) return;
    const d = this.depth, f = Math.max(0, this.video.currentTime) * d.fps;
    let i0 = Math.floor(f) % d.n; const i1 = (i0 + 1) % d.n;
    if (i0 !== this.cur) {
      this.tA.image.data.set(d.frames[i0]); this.tA.needsUpdate = true;
      this.tB.image.data.set(d.frames[i1]); this.tB.needsUpdate = true;
      this.cur = i0;
    }
    const u = this.mat.uniforms;
    u.uMix.value = f - Math.floor(f);
    u.uRange.value = S.depth; u.uPop.value = S.pop; u.uE0.value.set(0, 0, S.viewDist);
    u.uEye.value.set(eye.x, eye.y, eye.z); u.uRelight.value = S.relight * 0.6; u.uShine.value = S.relight * 0.3;
    u.uEdgeShade.value = 0.3;
    u.uEq.value = S.eq;
  }
}
