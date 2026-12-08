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
uniform sampler2D uDepth; uniform vec4 uRect; uniform float uRange; uniform float uPop; uniform vec3 uE0; uniform float uZBias;
varying vec2 vUv; varying float vD; varying vec3 vP;
void main(){
  vUv = uv;
  float d = texture2D(uDepth, uv).r;          // 0 = far, 1 = near
  vD = d;
  float z = uRange * (d - (1.0 - uPop)) + uZBias;
  vec2 S = uRect.xy + (uv - 0.5) * uRect.zw;   // where this pixel sits on the screen
  float t = (uE0.z - z) / uE0.z;               // keep the photo untouched from the home eye position
  vec3 P = vec3(uE0.xy + (S - uE0.xy) * t, z);
  vec4 W = modelMatrix * vec4(P, 1.0);         // includes zoom (scene moved toward/away from you)
  vP = W.xyz;
  gl_Position = projectionMatrix * viewMatrix * W;
}`;
const photoFS = `
uniform sampler2D uPhoto; uniform sampler2D uDepth; uniform sampler2D uAlpha;
uniform float uEdgeShade; uniform float uUseAlpha; uniform vec2 uTexel; uniform vec4 uRect; uniform float uRange;
uniform vec3 uEye; uniform float uRelight; uniform float uShine;
varying vec2 vUv; varying float vD; varying vec3 vP;
void main(){
  float a = 1.0;
  if (uUseAlpha > 0.5) { a = texture2D(uAlpha, vUv).r; if (a < 0.03) discard; }
  vec4 c = texture2D(uPhoto, vUv);
  // Surface normal from the depth map -> light it, so shape reads as you move.
  vec2 st = uTexel * 2.0;
  float dl = texture2D(uDepth, vUv - vec2(st.x, 0.0)).r, dr = texture2D(uDepth, vUv + vec2(st.x, 0.0)).r;
  float dd = texture2D(uDepth, vUv - vec2(0.0, st.y)).r, du = texture2D(uDepth, vUv + vec2(0.0, st.y)).r;
  vec2 mm = 2.0 * st * uRect.zw;
  vec3 N = normalize(vec3(-(dr - dl) * uRange / mm.x, -(du - dd) * uRange / mm.y, 1.0));
  vec3 L = normalize(vec3(-0.35, 0.55, 0.75));
  vec3 V = normalize(uEye - vP);
  float diff = max(dot(N, L), 0.0);
  float spec = pow(max(dot(N, normalize(L + V)), 0.0), 48.0);
  c.rgb *= mix(1.0, 0.72 + 0.45 * diff, uRelight);
  c.rgb += spec * uShine * 0.35;
  // Shade stretched regions (big depth jumps) so any remaining smears read as shadow.
  float s = smoothstep(0.015, 0.06, fwidth(vD));
  c.rgb *= 1.0 - uEdgeShade * s;
  gl_FragColor = vec4(c.rgb, a);
  #include <colorspace_fragment>
}`;

function makeMat(transparent) {
  return new THREE.ShaderMaterial({
    vertexShader: photoVS, fragmentShader: photoFS, transparent, depthWrite: true,
    uniforms: {
      uPhoto: { value: null }, uDepth: { value: null }, uAlpha: { value: null }, uRect: { value: new THREE.Vector4() },
      uRange: { value: 90 }, uPop: { value: 0.35 }, uE0: { value: new THREE.Vector3(0, 0, 350) }, uZBias: { value: 0 },
      uEdgeShade: { value: 0.3 }, uUseAlpha: { value: 0 }, uTexel: { value: new THREE.Vector2(1 / 640, 1 / 640) },
      uEye: { value: new THREE.Vector3(0, 0, 350) }, uRelight: { value: 0.25 }, uShine: { value: 0.15 },
    },
  });
}

function dataTex(t) {
  const half = new Uint16Array(t.data.length);
  for (let i = 0; i < half.length; i++) half[i] = THREE.DataUtils.toHalfFloat(t.data[i]);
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
  }
  _own(t) { this.owned.push(t); return t; }

  // Quick single-layer view (shown right away while the layers are being built).
  setSimple(canvas, depthTex, renderer) {
    this._reset(canvas.width / canvas.height);
    const u = this.fgMat.uniforms, p = this._own(photoTex(canvas, renderer)), d = this._own(dataTex(depthTex));
    u.uPhoto.value = p; u.uDepth.value = d; u.uUseAlpha.value = 0; u.uAlpha.value = null;
    u.uTexel.value.set(1 / depthTex.w, 1 / depthTex.h);
    this.bg.visible = false; this.layered = false;
  }

  // Full layered view.
  setLayers(fgCanvas, bgCanvas, L, renderer) {
    this._reset(fgCanvas.width / fgCanvas.height);
    const fu = this.fgMat.uniforms, bu = this.bgMat.uniforms;
    const fgT = this._own(photoTex(fgCanvas, renderer)), bgT = this._own(photoTex(bgCanvas, renderer));
    const fgD = this._own(dataTex(L.fgD)), bgD = this._own(dataTex(L.bgD)), al = this._own(dataTex(L.alpha));
    fu.uPhoto.value = fgT; fu.uDepth.value = fgD; fu.uAlpha.value = al; fu.uUseAlpha.value = 1; fu.uZBias.value = 0.4;
    bu.uPhoto.value = bgT; bu.uDepth.value = bgD; bu.uUseAlpha.value = 0; bu.uZBias.value = 0;
    fu.uTexel.value.set(1 / L.fgD.w, 1 / L.fgD.h); bu.uTexel.value.set(1 / L.bgD.w, 1 / L.bgD.h);
    this.bg.visible = true; this.layered = true;
  }

  layout(W, H, S) {
    const a = this.aspect, sa = W / H;
    let w, h;
    if ((S.fit === 'fill') === (a > sa)) { h = H; w = H * a; } else { w = W; h = W / a; }
    const over = S.fit === 'fill' ? 1.06 : 1.0;   // a little overscan so edges don't show when you lean
    for (const m of [this.fgMat, this.bgMat]) m.uniforms.uRect.value.set(0, 0, w * over, h * over);
  }

  update(S, eye) {
    for (const m of [this.fgMat, this.bgMat]) {
      const u = m.uniforms;
      u.uRange.value = S.depth; u.uPop.value = S.pop; u.uE0.value.set(0, 0, S.viewDist);
      u.uEye.value.set(eye.x, eye.y, eye.z); u.uRelight.value = S.relight; u.uShine.value = S.relight * 0.6;
      u.uEdgeShade.value = this.layered ? 0.15 : 0.3;
    }
  }
}
