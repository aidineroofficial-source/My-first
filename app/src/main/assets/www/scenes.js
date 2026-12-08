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
    const key = new THREE.DirectionalLight(0xffffff, 2.2); key.position.set(60, 140, 300); this.group.add(key);
    const rim = new THREE.DirectionalLight(0x8b6cff, 1.6); rim.position.set(-120, -60, -200); this.group.add(rim);
    const fill = new THREE.PointLight(0x2ee6ff, 3, 0, 0); fill.position.set(0, -H * 0.3, -60); this.group.add(fill);

    const mat = (c, e = 0) => new THREE.MeshStandardMaterial({ color: c, metalness: 0.35, roughness: 0.25, emissive: c, emissiveIntensity: e });
    const add = (geo, m, x, y, z, spin = 0, bob = 0) => {
      const o = new THREE.Mesh(geo, m); o.position.set(x, y, z);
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
    this.group.traverse((o) => { if (o.geometry) o.geometry.dispose(); if (o.material) o.material.dispose(); });
    this.group.clear(); this.objects = [];
  }
}

// ---------- Photo -> depth mesh ----------------------------------------------------------------

const photoVS = `
uniform sampler2D uDepth; uniform vec4 uRect; uniform float uRange; uniform float uPop; uniform vec3 uE0;
varying vec2 vUv; varying float vD;
void main(){
  vUv = uv;
  float d = texture2D(uDepth, uv).r;          // 0 = far, 1 = near
  vD = d;
  float z = uRange * (d - (1.0 - uPop));       // mm; > 0 means in front of the glass
  vec2 S = uRect.xy + (uv - 0.5) * uRect.zw;   // where this pixel sits on the screen
  // Push the point along the ray from the "home" eye so the photo looks untouched from there.
  float t = (uE0.z - z) / uE0.z;
  vec3 P = vec3(uE0.xy + (S - uE0.xy) * t, z);
  gl_Position = projectionMatrix * viewMatrix * vec4(P, 1.0);
}`;
const photoFS = `
uniform sampler2D uPhoto; uniform float uEdgeShade;
varying vec2 vUv; varying float vD;
void main(){
  vec4 c = texture2D(uPhoto, vUv);
  // Where the mesh is stretched across a depth jump, shade it a little so smears read as shadow.
  float s = smoothstep(0.015, 0.06, fwidth(vD));
  c.rgb *= 1.0 - uEdgeShade * s;
  gl_FragColor = c;
  #include <colorspace_fragment>
}`;

export class PhotoScene {
  constructor() {
    this.group = new THREE.Group();
    this.mat = new THREE.ShaderMaterial({
      vertexShader: photoVS, fragmentShader: photoFS,
      uniforms: {
        uPhoto: { value: null }, uDepth: { value: null }, uRect: { value: new THREE.Vector4() },
        uRange: { value: 90 }, uPop: { value: 0.35 }, uE0: { value: new THREE.Vector3(0, 0, 350) },
        uEdgeShade: { value: 0.35 },
      },
    });
    this.mesh = null; this.aspect = 1;
  }

  setPhoto(canvas, depth, renderer) {
    const u = this.mat.uniforms;
    if (u.uPhoto.value) u.uPhoto.value.dispose();
    if (u.uDepth.value) u.uDepth.value.dispose();
    const tex = new THREE.CanvasTexture(canvas);
    tex.colorSpace = THREE.SRGBColorSpace;
    tex.anisotropy = renderer.capabilities.getMaxAnisotropy();
    tex.generateMipmaps = true; tex.minFilter = THREE.LinearMipmapLinearFilter;
    u.uPhoto.value = tex;
    const dt = new THREE.DataTexture(depth.data, depth.w, depth.h, THREE.RedFormat, THREE.UnsignedByteType);
    dt.unpackAlignment = 1; dt.minFilter = THREE.LinearFilter; dt.magFilter = THREE.LinearFilter;
    dt.wrapS = dt.wrapT = THREE.ClampToEdgeWrapping; dt.needsUpdate = true;
    u.uDepth.value = dt;
    this.aspect = canvas.width / canvas.height;

    if (this.mesh) { this.group.remove(this.mesh); this.mesh.geometry.dispose(); }
    const segX = 360, segY = Math.max(2, Math.round(segX / this.aspect));
    this.mesh = new THREE.Mesh(new THREE.PlaneGeometry(1, 1, segX, segY), this.mat);
    this.mesh.frustumCulled = false;
    this.group.add(this.mesh);
  }

  layout(W, H, S) {
    const a = this.aspect, sa = W / H;
    let w, h;
    if ((S.fit === 'fill') === (a > sa)) { h = H; w = H * a; } else { w = W; h = W / a; }
    const over = S.fit === 'fill' ? 1.05 : 1.0;   // a little overscan so edges don't show when you lean
    this.mat.uniforms.uRect.value.set(0, 0, w * over, h * over);
  }

  update(S) {
    const u = this.mat.uniforms;
    u.uRange.value = S.depth; u.uPop.value = S.pop; u.uE0.value.set(0, 0, S.viewDist);
  }
}
